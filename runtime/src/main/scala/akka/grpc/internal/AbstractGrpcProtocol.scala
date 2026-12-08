/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import akka.annotation.InternalStableApi
import akka.NotUsed
import akka.actor.Cancellable
import akka.grpc.{ GrpcProtocol, GrpcServiceException }
import akka.grpc.GrpcProtocol.{ Frame, GrpcProtocolReader, GrpcProtocolWriter }
import akka.http.javadsl.{ model => jmodel }
import akka.http.scaladsl.model.HttpEntity.ChunkStreamPart
import akka.http.scaladsl.model.{ ContentType, HttpHeader, HttpResponse, MediaType, Trailer }
import akka.stream.Attributes
import akka.stream.impl.io.ByteStringParser
import akka.stream.impl.io.ByteStringParser.{ ByteReader, ParseResult, ParseStep }
import akka.stream.scaladsl.Flow
import akka.stream.stage.GraphStageLogic
import akka.util.{ ByteString, ByteStringBuilder }
import io.grpc.StatusException

import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import scala.collection.immutable
import scala.concurrent.duration._

// Methods called (newReader, newWriter) from outside akka-grpc. Not extended outside akka-grpc.
@InternalStableApi
abstract class AbstractGrpcProtocol(subType: String) extends GrpcProtocol {

  override val contentType: ContentType.Binary =
    MediaType.applicationBinary(s"$subType+proto", MediaType.Compressible).toContentType

  override val mediaTypes: Set[jmodel.MediaType] =
    Set(contentType.mediaType, MediaType.applicationBinary(subType, MediaType.Compressible))

  private lazy val knownWriters = Codecs.supportedCodecs.map(c => c -> writer(c)).toMap.withDefault(writer)
  private val knownReaders = new ConcurrentHashMap[(Codec, Int, Boolean), GrpcProtocolReader]()

  /**
   * Obtains a writer for this protocol:
   * @param codec the compression codec to apply to data frame contents.
   */
  override def newWriter(codec: Codec): GrpcProtocolWriter = knownWriters(codec)

  /**
   * Obtains a reader for this protocol.
   *
   * @param codec the codec to use for compressed frames.
   */
  override def newReader(codec: Codec): GrpcProtocolReader = newReader(codec, GrpcProtocol.DefaultMaxMessageSize)

  override def newReader(codec: Codec, maxMessageSize: Int): GrpcProtocolReader =
    newReader(codec, maxMessageSize, drainRejected = true)

  /**
   * A reader for responses: when a message is rejected it cancels the response instead of reading the rest of it.
   */
  private[grpc] def newClientReader(codec: Codec, maxMessageSize: Int): GrpcProtocolReader =
    newReader(codec, maxMessageSize, drainRejected = false)

  private def newReader(codec: Codec, maxMessageSize: Int, drainRejected: Boolean): GrpcProtocolReader = {
    require(maxMessageSize > 0, "maxMessageSize must be larger than 0")
    knownReaders.computeIfAbsent(
      (codec, maxMessageSize, drainRejected),
      _ => reader(codec, maxMessageSize, drainRejected))
  }

  protected def writer(codec: Codec): GrpcProtocolWriter

  protected def reader(codec: Codec): GrpcProtocolReader

  // Concrete so that subclasses compiled against earlier versions keep linking, they ignore the limit
  protected def reader(codec: Codec, maxMessageSize: Int, drainRejected: Boolean): GrpcProtocolReader = reader(codec)

}
object AbstractGrpcProtocol {
  // How long a server reader keeps discarding a rejected request, so the status can be written first
  private[grpc] val DrainGracePeriod: FiniteDuration = 5.seconds

  /** Field marker to signal the start of an uncompressed frame */
  private val notCompressed: ByteString = ByteString(0)

  /** Field marker to signal the start of an frame compressed according to the Message-Encoding from the header */
  private val compressed: ByteString = ByteString(1)

  def fieldType(codec: Codec) = if (codec == Identity) notCompressed else compressed

  /**
   * Adjusts the compressibility of a content type to suit a message encoding.
   * @param contentType the content type for the gRPC protocol.
   * @param codec the message encoding being used to encode objects.
   * @return the provided content type, with the compressibility adapted to reflect whether HTTP transport level compression should be used.
   */
  private def adjustCompressibility(contentType: ContentType.Binary, codec: Codec): ContentType.Binary =
    contentType.mediaType
      .withComp(codec match {
        case Identity => MediaType.Compressible
        case _        => MediaType.NotCompressible
      })
      .toContentType

  @deprecated("2.1.0", "In favor of overload that takes Booleans to specify flags")
  def encodeFrameData(frameType: ByteString, data: ByteString): ByteString = {
    val length = data.length
    val encodedLength = ByteString.fromArrayUnsafe(
      Array((length >> 24).toByte, (length >> 16).toByte, (length >> 8).toByte, length.toByte))
    frameType ++ encodedLength ++ data
  }
  def encodeFrameData(data: ByteString, isCompressed: Boolean, isTrailer: Boolean): ByteString = {
    implicit val byteOrder = ByteOrder.BIG_ENDIAN
    val length = data.length
    val builder = new ByteStringBuilder()
    builder.sizeHint(5)
    val flags =
      (if (isCompressed) 1 else 0) | (if (isTrailer) 0x80 else 0)

    builder // ...
      .putByte(flags.toByte)
      .putInt(length)
      .++=(data)
      .result()
  }

  def writer(
      protocol: GrpcProtocol,
      codec: Codec,
      encodeFrame: Frame => ChunkStreamPart,
      encodeDataToResponse: (ByteString, immutable.Seq[HttpHeader], Trailer) => HttpResponse): GrpcProtocolWriter =
    GrpcProtocolWriter(
      adjustCompressibility(protocol.contentType, codec),
      codec,
      encodeFrame,
      encodeDataToResponse,
      Flow[Frame].map(encodeFrame))

  // Kept for binary compatibility
  def reader(
      codec: Codec,
      decodeFrame: (Int, ByteString) => Frame,
      preDecodeStrict: ByteString => ByteString = null,
      preDecodeFlow: Flow[ByteString, ByteString, NotUsed] = null): GrpcProtocolReader =
    reader(codec, decodeFrame, GrpcProtocol.DefaultMaxMessageSize, true, preDecodeStrict, preDecodeFlow)

  def reader(
      codec: Codec,
      decodeFrame: (Int, ByteString) => Frame,
      maxMessageSize: Int,
      drainRejected: Boolean,
      preDecodeStrict: ByteString => ByteString,
      preDecodeFlow: Flow[ByteString, ByteString, NotUsed]): GrpcProtocolReader =
    reader(codec, decodeFrame, maxMessageSize, drainRejected, preDecodeStrict, preDecodeFlow, 0)

  def reader(
      codec: Codec,
      decodeFrame: (Int, ByteString) => Frame,
      maxMessageSize: Int,
      drainRejected: Boolean,
      preDecodeStrict: ByteString => ByteString,
      preDecodeFlow: Flow[ByteString, ByteString, NotUsed],
      reservedFlags: Int): GrpcProtocolReader = {
    val strictAdapter: ByteString => ByteString = if (preDecodeStrict eq null) identity else preDecodeStrict
    val adapter: Flow[ByteString, Frame, NotUsed] => Flow[ByteString, Frame, NotUsed] =
      if (preDecodeFlow eq null) identity
      else x => Flow[ByteString].via(preDecodeFlow).via(x)

    // strict decoder
    def decoder(bs: ByteString): ByteString = try {
      val reader = new ByteReader(strictAdapter(bs))
      val frameType = reader.readByte()
      val length = reader.readIntBE()
      if (length < 0 || length > maxMessageSize) throw Codec.messageTooLarge(maxMessageSize)
      val data = reader.take(length)
      if (reader.hasRemaining) throw MalformedInput.exception("Unexpected data after frame")
      if ((frameType & (0x80 | reservedFlags)) == 0) codec.uncompress((frameType & 1) == 1, data, maxMessageSize)
      else throw MalformedInput.exception("Cannot read unknown frame")
    } catch {
      case ByteStringParser.NeedMoreData =>
        if (bs.isEmpty) throw new MissingParameterException
        else throw MalformedInput.exception("Truncated frame")
    }

    GrpcProtocolReader(
      codec,
      decoder,
      adapter(Flow.fromGraph(
        new GrpcFramingDecoderStage(codec, decodeFrame, maxMessageSize, drainRejected, reservedFlags = reservedFlags))))
  }

  private final val InitialFrameBufferSize = 64 * 1024

  class GrpcFramingDecoderStage(
      codec: Codec,
      deframe: (Int, ByteString) => Frame,
      maxMessageSize: Int,
      drainRejected: Boolean,
      drainGracePeriod: FiniteDuration = AbstractGrpcProtocol.DrainGracePeriod,
      reservedFlags: Int = 0)
      extends ByteStringParser[Frame] {
    // Kept for binary compatibility
    def this(codec: Codec, deframe: (Int, ByteString) => Frame) =
      this(codec, deframe, GrpcProtocol.DefaultMaxMessageSize, true)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new ParsingLogic {
        startWith(ReadFrameHeader)

        private var drainTimeout: Cancellable = Cancellable.alreadyCancelled
        private val stopDraining = getAsyncCallback[Unit](_ => completeStage())

        override def postStop(): Unit = drainTimeout.cancel()

        trait Step extends ParseStep[Frame]

        object ReadFrameHeader extends Step {
          override def onTruncation(): Unit = failStage(MalformedInput.exception("Truncated frame"))

          override def parse(reader: ByteReader): ParseResult[Frame] = {
            val frameType = reader.readByte()
            if ((frameType & reservedFlags) != 0)
              throw MalformedInput.exception("Cannot read unknown frame")
            // If we want to support > 2GB frames, this should be unsigned
            val length = reader.readIntBE()

            if (length < 0 || length > maxMessageSize) reject(Codec.messageTooLarge(maxMessageSize))
            else if (length == 0) ParseResult(Some(deframe(frameType, ByteString.empty)), ReadFrameHeader)
            else ParseResult(None, ReadFrame(frameType, length), acceptUpstreamFinish = false)
          }
        }

        sealed case class ReadFrame(frameType: Int, length: Int) extends Step {
          private val compression = (frameType & 0x01) == 1

          // A frame that is not complete in the parser buffer is copied into one array, doubled as needed
          // and never larger than the frame. The parser buffer itself is compacted on every few pushes, making
          // large frames quadratic to buffer. Copying also stops slices from keeping their backing arrays alive.
          private var buffer: Array[Byte] = null
          private var received = 0

          private def append(bytes: ByteString): Unit = {
            val needed = received.toLong + bytes.length
            if (buffer eq null)
              buffer = new Array[Byte](math.min(length.toLong, math.max(bytes.length, InitialFrameBufferSize)).toInt)
            else if (needed > buffer.length)
              buffer = java.util.Arrays
                .copyOf(buffer, math.min(length.toLong, math.max(buffer.length.toLong * 2, needed)).toInt)
            bytes.copyToArray(buffer, received, bytes.length)
            received += bytes.length
          }

          override def canWorkWithPartialData: Boolean = true

          override def onTruncation(): Unit = failStage(MalformedInput.exception("Truncated frame"))

          override def parse(reader: ByteReader): ParseResult[Frame] =
            try {
              val missing = length - received
              if (reader.remainingSize < missing) {
                append(reader.takeAll())
                throw ByteStringParser.NeedMoreData
              }
              val data =
                if (received == 0) reader.take(length)
                else {
                  append(reader.take(missing))
                  val complete = ByteString.fromArrayUnsafe(buffer)
                  buffer = null
                  complete
                }
              ParseResult(
                Some(deframe(frameType, codec.uncompress(compression, data, maxMessageSize))),
                ReadFrameHeader)
            } catch {
              case e: GrpcServiceException => reject(e)
              case s: StatusException =>
                failStage(s) // handle explicitly to avoid noisy log
                ParseResult(None, Failed)
            }
        }

        // With drainRejected the error goes downstream at once, but upstream is not cancelled: cancelling
        // the request entity would make Akka HTTP reset the HTTP/2 stream and hide the status from the caller.
        // The rest of the input is read and dropped, without buffering it, until the drain grace period is over.
        private def reject(error: GrpcServiceException): ParseResult[Frame] =
          if (drainRejected) {
            fail(shape.out, error)
            drainTimeout = materializer.scheduleOnce(drainGracePeriod, () => stopDraining.invoke(()))
            ParseResult(None, Discard)
          } else {
            failStage(error)
            ParseResult(None, Failed)
          }

        case object Discard extends Step {
          override def canWorkWithPartialData: Boolean = true
          override def parse(reader: ByteReader): ParseResult[Frame] = {
            reader.takeAll()
            throw ByteStringParser.NeedMoreData
          }
          override def onTruncation(): Unit = completeStage()
        }

        case object Failed extends Step {
          override def parse(reader: ByteReader): ParseResult[Frame] = ParseResult(None, Failed)
        }
      }
  }
}
