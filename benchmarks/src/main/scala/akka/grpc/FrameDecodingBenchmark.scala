/*
 * Copyright (C) 2021-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc

import akka.actor.ActorSystem
import akka.grpc.GrpcProtocol.{ DataFrame, GrpcProtocolReader, GrpcProtocolWriter }
import akka.grpc.internal.{ Codec, GrpcProtocolNative, GrpcProtocolWebText, Gzip, Identity }
import akka.http.scaladsl.model.HttpEntity
import akka.stream.scaladsl.Source
import akka.util.ByteString
import grpc.reflection.v1alpha.reflection.{ ServerReflection, ServerReflectionRequest }
import org.openjdk.jmh.annotations._
import org.openjdk.jmh.infra.Blackhole

import scala.concurrent.Await
import scala.concurrent.duration.Duration
import scala.util.Random

object FrameBenchmarkSupport {
  // Every invocation decodes this many payload bytes, however they are split into messages
  val TotalBytes: Int = 8 * 1024 * 1024
  // The size of an HTTP/2 DATA frame by default
  val ChunkSize: Int = 16 * 1024

  def messageCount(messageSize: Int): Int = math.max(1, TotalBytes / messageSize)

  // Compresses about 2:1
  def payload(size: Int): ByteString = {
    val random = new Random(42)
    val alphabet = "abcdefghijklmnop".getBytes("US-ASCII")
    ByteString.fromArrayUnsafe(Array.fill(size)(alphabet(random.nextInt(alphabet.length))))
  }

  def frame(writer: GrpcProtocolWriter, messageSize: Int): ByteString =
    writer.encodeFrame(DataFrame(payload(messageSize))) match {
      case chunk: HttpEntity.Chunk => chunk.data
      case other                   => throw new IllegalStateException(s"Unexpected $other")
    }

  def repeated(frame: ByteString, count: Int): ByteString = {
    val builder = ByteString.newBuilder
    var i = 0
    while (i < count) { builder ++= frame; i += 1 }
    builder.result()
  }
}

// Decodes a stream of frames the way a server reads a request body, in chunks of the HTTP/2 frame size.
abstract class StreamedFrameDecodingBenchmark extends CommonBenchmark {
  import FrameBenchmarkSupport._

  implicit val system: ActorSystem = ActorSystem("bench")

  def codec: Codec
  def messageSize: Int
  def newReader(): GrpcProtocolReader = GrpcProtocolNative.newReader(codec)
  def encodeStream(frames: ByteString): ByteString = frames

  var reader: GrpcProtocolReader = _
  var chunks: Vector[ByteString] = _

  @Setup
  def setup(): Unit = {
    reader = newReader()
    val frames = repeated(frame(GrpcProtocolNative.newWriter(codec), messageSize), messageCount(messageSize))
    chunks = encodeStream(frames).grouped(ChunkSize).toVector
  }

  @Benchmark
  def decodeStream(): Long = {
    val decoded = Await.result(Source(chunks).via(reader.dataFrameDecoder).runFold(0L)(_ + _.length), Duration.Inf)
    assert(decoded == messageCount(messageSize).toLong * messageSize)
    decoded
  }

  // Like decodeStream, and then reads every byte of each message, as deserializing it does.
  // Frames kept as slices of the received chunks are copied here, frames decoded into one array are copied again.
  protected def decodeAndCopy(bh: Blackhole): Long = {
    val decoded = Await.result(
      Source(chunks).via(reader.dataFrameDecoder).runFold(0L) { (total, data) =>
        val bytes = data.toArray
        bh.consume(bytes)
        total + bytes.length
      },
      Duration.Inf)
    assert(decoded == messageCount(messageSize).toLong * messageSize)
    decoded
  }

  @TearDown
  def tearDown(): Unit = system.terminate()
}

// Large messages arrive in many chunks, which is where buffering one frame costs the most.
class IdentityFrameDecodingBenchmark extends StreamedFrameDecodingBenchmark {
  @Param(Array("16", "65536", "1048576", "8388608"))
  var size: Int = _
  def messageSize: Int = size
  def codec: Codec = Identity

  @Benchmark
  def decodeAndCopyStream(bh: Blackhole): Long = decodeAndCopy(bh)
}

class GzipFrameDecodingBenchmark extends StreamedFrameDecodingBenchmark {
  @Param(Array("1024", "262144", "4194304"))
  var size: Int = _
  def messageSize: Int = size
  def codec: Codec = Gzip
}

// The grpc-web-text body is base64 encoded as a whole, split at multiples of 4 characters.
class WebTextFrameDecodingBenchmark extends StreamedFrameDecodingBenchmark {
  @Param(Array("1024", "262144", "4194304"))
  var size: Int = _
  def messageSize: Int = size
  def codec: Codec = Identity
  override def newReader(): GrpcProtocolReader = GrpcProtocolWebText.newReader(codec)
  override def encodeStream(frames: ByteString): ByteString = frames.encodeBase64

  @Benchmark
  def decodeAndCopyStream(bh: Blackhole): Long = decodeAndCopy(bh)
}

// Decodes one whole frame, as for a unary request with a strict entity.
class StrictFrameDecodingBenchmark extends CommonBenchmark {
  import FrameBenchmarkSupport._

  @Param(Array("16", "65536", "1048576"))
  var size: Int = _
  @Param(Array("identity", "gzip"))
  var encoding: String = _

  var reader: GrpcProtocolReader = _
  var frame: ByteString = _

  @Setup
  def setup(): Unit = {
    val codec: Codec = if (encoding == "gzip") Gzip else Identity
    reader = GrpcProtocolNative.newReader(codec)
    frame = FrameBenchmarkSupport.frame(GrpcProtocolNative.newWriter(codec), size)
  }

  @Benchmark
  def decodeFrames(): Long = {
    var total = 0L
    var i = 0
    val count = messageCount(size)
    while (i < count) {
      total += reader.decodeSingleFrame(frame).length
      i += 1
    }
    total
  }
}

// Decodes a stream of frames and then parses a protobuf message from each, as a service reading a request stream does.
class IdentityProtobufDecodingBenchmark extends CommonBenchmark {
  import FrameBenchmarkSupport._

  implicit val system: ActorSystem = ActorSystem("bench")

  @Param(Array("1024", "16384", "65536", "262144", "1048576"))
  var size: Int = _

  val serializer = ServerReflection.Serializers.ServerReflectionRequestSerializer
  var reader: GrpcProtocolReader = _
  var chunks: Vector[ByteString] = _

  @Setup
  def setup(): Unit = {
    reader = GrpcProtocolNative.newReader(Identity)
    val message = ServerReflectionRequest(host = "x" * size)
    val frame = GrpcProtocolNative.newWriter(Identity).encodeFrame(DataFrame(serializer.serialize(message))) match {
      case chunk: HttpEntity.Chunk => chunk.data
      case other                   => throw new IllegalStateException(s"Unexpected $other")
    }
    chunks = repeated(frame, messageCount(size)).grouped(ChunkSize).toVector
  }

  @Benchmark
  def decodeAndParse(): Long = {
    val parsed = Await.result(
      Source(chunks)
        .via(reader.dataFrameDecoder)
        .runFold(0L)((total, data) => total + serializer.deserialize(data).host.length),
      Duration.Inf)
    assert(parsed == messageCount(size).toLong * size)
    parsed
  }

  @TearDown
  def tearDown(): Unit = system.terminate()
}
