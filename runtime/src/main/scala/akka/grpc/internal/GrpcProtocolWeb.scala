/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import akka.annotation.InternalStableApi
import akka.NotUsed
import akka.grpc.GrpcProtocol
import akka.grpc.GrpcProtocol._
import akka.http.scaladsl.model._
import akka.http.scaladsl.model.HttpEntity.{ Chunk, ChunkStreamPart }
import akka.http.scaladsl.model.headers.RawHeader
import akka.stream.scaladsl.Flow
import akka.util.{ ByteString, ByteStringBuilder }
import io.grpc.Status
import scala.collection.immutable

// Only the supertype of the gRPC-web objects. Not extended outside akka-grpc.
@InternalStableApi
abstract class GrpcProtocolWebBase(subType: String) extends AbstractGrpcProtocol(subType) {
  protected def postEncode(frame: ByteString): ByteString
  protected def preDecodeStrict(frame: ByteString): ByteString
  protected def preDecodeFlow: Flow[ByteString, ByteString, NotUsed]

  override protected def writer(codec: Codec): GrpcProtocolWriter =
    AbstractGrpcProtocol.writer(this, codec, frame => encodeFrame(codec, frame), encodeDataToResponse(codec))

  override protected def reader(codec: Codec): GrpcProtocolReader =
    reader(codec, GrpcProtocol.DefaultMaxMessageSize, drainRejected = true)

  override protected def reader(codec: Codec, maxMessageSize: Int, drainRejected: Boolean): GrpcProtocolReader =
    // 0x80 marks a trailer frame and 0x01 a compressed one, the other bits are reserved
    AbstractGrpcProtocol.reader(codec, decodeFrame, maxMessageSize, drainRejected, preDecodeStrict, preDecodeFlow, 0x7e)

  private def encodeFrame(codec: Codec, frame: Frame): ChunkStreamPart =
    Chunk(postEncode(encodeFrameToBytes(codec, frame)))

  private def encodeDataToResponse(
      codec: Codec)(data: ByteString, headers: immutable.Seq[HttpHeader], trailer: Trailer): HttpResponse =
    HttpResponse(
      status = StatusCodes.OK,
      headers = headers,
      entity =
        HttpEntity.Strict(contentType, encodeDataToFrameBytes(codec, data, trailer), reportContentLength = false),
      protocol = HttpProtocols.`HTTP/1.1`)

  private def encodeDataToFrameBytes(codec: Codec, data: ByteString, trailer: Trailer): ByteString = {
    val trailerData = encodeTrailerHeaders(trailer.headers.iterator)
    val trailerFrame =
      AbstractGrpcProtocol.encodeFrameData(codec.compress(trailerData), codec.isCompressed, isTrailer = true)
    postEncode(encodeFrameToBytes(codec, DataFrame(data)) ++ trailerFrame)
  }

  private def encodeFrameToBytes(codec: Codec, frame: Frame): ByteString =
    frame match {
      case DataFrame(data) =>
        AbstractGrpcProtocol.encodeFrameData(codec.compress(data), codec.isCompressed, isTrailer = false)
      case TrailerFrame(trailer) =>
        AbstractGrpcProtocol.encodeFrameData(
          codec.compress(encodeTrailerHeaders(trailer.iterator.map(h => h.lowercaseName -> h.value))),
          codec.isCompressed,
          isTrailer = true)
    }

  private final def decodeFrame(frameHeader: Int, data: ByteString): Frame =
    if ((frameHeader & 0x80) == 0) DataFrame(data) else TrailerFrame(decodeTrailer(data))

  private final def encodeTrailerHeaders(trailerHeaders: Iterator[(String, String)]): ByteString = {
    val builder = new ByteStringBuilder
    while (trailerHeaders.hasNext) {
      val (header, value) = trailerHeaders.next()
      builder.append(ByteString(header.toLowerCase)).putByte(':').append(ByteString(value)).putByte('\r').putByte('\n')
    }
    builder.result()
  }

  private final def decodeTrailer(data: ByteString): List[HttpHeader] = {
    def malformed = Status.INTERNAL.withDescription("Malformed trailer in gRPC-web frame").asRuntimeException()
    val text = data.utf8String
    if (text.isEmpty) Nil
    else if (!text.endsWith("\r\n")) throw malformed
    else
      text
        .dropRight(2)
        .split("\r\n", -1)
        .iterator
        .map { line =>
          val i = line.indexOf(':')
          val name = if (i > 0) line.substring(0, i) else ""
          if (name.isEmpty || !name.forall(TrailerNameChar) || line.exists(c => c == '\r' || c == '\n')) throw malformed
          RawHeader(name, line.substring(i + 1).trim): HttpHeader
        }
        .toList
  }

  private val TrailerNameChar: Char => Boolean = c => c.isLetterOrDigit && c < 128 || "!#$%&'*+-.^_`|~".indexOf(c) >= 0

}

/**
 * Implementation of the gRPC Web protocol.
 *
 * Protocol:
 *  - Data frames are encoded to a stream of [[Chunk]] as per the gRPC-web specification.
 *  - Trailer frames are encoded to a [[Chunk]] (containing a marked trailer frame) as per the gRPC-web specification.
 */
// Methods called (newReader, newWriter) from outside akka-grpc.
@InternalStableApi
object GrpcProtocolWeb extends GrpcProtocolWebBase("grpc-web") {

  override final def postEncode(frame: ByteString): ByteString = frame

  override final def preDecodeStrict(frame: ByteString): ByteString = frame

  override final def preDecodeFlow: Flow[ByteString, ByteString, NotUsed] = Flow.apply
}

/**
 * The `application/grpc-web-text+proto` variant of gRPC.
 *
 * This is the same as `application/grpc-web+proto`, but with each chunk of the frame encoded gRPC data also base64 encoded.
 */
// Methods called (newReader, newWriter) from outside akka-grpc.
@InternalStableApi
object GrpcProtocolWebText extends GrpcProtocolWebBase("grpc-web-text") {

  override final def postEncode(framed: ByteString): ByteString = framed.encodeBase64

  override final def preDecodeStrict(frame: ByteString): ByteString = DecodeBase64.decodeSegments(frame)

  override final def preDecodeFlow: Flow[ByteString, ByteString, NotUsed] = DecodeBase64()
}
