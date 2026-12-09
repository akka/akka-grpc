/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import akka.actor.ActorSystem
import akka.grpc.GrpcProtocol.{ DataFrame, Frame }
import akka.stream.scaladsl.{ Keep, Sink, Source }
import akka.stream.testkit.scaladsl.{ TestSink, TestSource }
import akka.testkit.TestKit
import akka.util.ByteString
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }
import org.scalatest.wordspec.AnyWordSpecLike

import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

class GrpcFramingDecoderSpec
    extends TestKit(ActorSystem("GrpcFramingDecoderSpec"))
    with AnyWordSpecLike
    with Matchers
    with ScalaFutures
    with BeforeAndAfterAll {

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(Span(30, Seconds), Span(50, Millis))

  override protected def afterAll(): Unit = shutdown()

  private val reader = GrpcProtocolNative.newReader(Identity)

  private def frameBytes(payload: ByteString): ByteString =
    AbstractGrpcProtocol.encodeFrameData(payload, isCompressed = false, isTrailer = false)

  private def payload(size: Int, seed: Int = 0): ByteString =
    ByteString.fromArrayUnsafe(Array.tabulate[Byte](size)(i => ((i + seed) % 251).toByte))

  // separate arrays per chunk, like data read from the network (slices of one array get merged without copying)
  private def networkChunks(bytes: ByteString, size: Int): Iterator[ByteString] =
    bytes.grouped(size).map(c => ByteString.fromArray(c.toArray))

  private def decode(chunks: Iterator[ByteString]): Seq[Frame] =
    Source.fromIterator(() => chunks).via(reader.frameDecoder).runWith(Sink.seq).futureValue

  "The gRPC framing decoder" should {
    "decode a large frame split in small chunks" in {
      val data = payload(1024 * 1024)
      decode(networkChunks(frameBytes(data), 1000)) shouldBe Seq(DataFrame(data))
    }

    "decode frames around the buffer size limits, in chunks" in {
      val sizes = Seq(64 * 1024 - 1, 64 * 1024, 64 * 1024 + 1, 256 * 1024 - 1, 256 * 1024, 256 * 1024 + 1, 600 * 1024)
      for (size <- sizes; chunkSize <- Seq(1000, 16 * 1024, 100000)) {
        val data = payload(size, size)
        decode(networkChunks(frameBytes(data) ++ frameBytes(data), chunkSize)) shouldBe Seq(
          DataFrame(data),
          DataFrame(data))
      }
    }

    "decode several frames, with chunks that split headers and bodies" in {
      val datas = Seq(payload(10), payload(0), payload(5000, 1), payload(1), payload(70000, 2))
      val bytes = datas.map(frameBytes).reduce(_ ++ _)
      for (chunkSize <- Seq(1, 3, 5, 7, 4096, 100000))
        decode(networkChunks(bytes, chunkSize)) shouldBe datas.map(DataFrame(_))
    }

    "fail when the stream ends in the middle of a frame body" in {
      val bytes = frameBytes(payload(1000))
      val probe = Source(bytes.take(500).grouped(100).toList).via(reader.frameDecoder).runWith(TestSink[Frame]())
      probe.request(1).expectError().getMessage shouldBe "INTERNAL: Truncated frame"
    }

    "fail when the stream ends in the middle of a header" in {
      val probe = Source.single(ByteString(0, 0, 0)).via(reader.frameDecoder).runWith(TestSink[Frame]())
      probe.request(1).expectError().getMessage shouldBe "INTERNAL: Truncated frame"
    }

    "fail when the stream ends right after a complete header" in {
      val probe = Source.single(frameBytes(payload(1000)).take(5)).via(reader.frameDecoder).runWith(TestSink[Frame]())
      probe.request(1).expectError().getMessage shouldBe "INTERNAL: Truncated frame"
    }

    "decode a gzip compressed frame split in chunks" in {
      val gzipReader = GrpcProtocolNative.newReader(Gzip)
      val data = payload(500000)
      val bytes = AbstractGrpcProtocol.encodeFrameData(Gzip.compress(data), isCompressed = true, isTrailer = false)
      val frames =
        Source.fromIterator(() => networkChunks(bytes, 777)).via(gzipReader.frameDecoder).runWith(Sink.seq).futureValue
      frames shouldBe Seq(DataFrame(data))
    }

    "not keep the backing arrays of earlier chunks reachable while a frame is incomplete" in {
      // each chunk is a small slice of a large array, which a retained slice would keep alive
      val refs = new java.util.concurrent.CopyOnWriteArrayList[java.lang.ref.WeakReference[Array[Byte]]]()
      def slicedChunk(bytes: ByteString): ByteString = {
        val backing = new Array[Byte](256 * 1024)
        refs.add(new java.lang.ref.WeakReference(backing))
        bytes.copyToArray(backing, 1000, bytes.length)
        ByteString.fromArrayUnsafe(backing, 1000, bytes.length)
      }
      val bytes = frameBytes(payload(100000))
      // created one at a time, so the test itself holds no reference to them
      val chunks = bytes.grouped(4096).map(slicedChunk)
      val chunkCount = (bytes.length + 4095) / 4096
      val (pub, sub) = TestSource[ByteString]().via(reader.frameDecoder).toMat(TestSink[Frame]())(Keep.both).run()
      sub.request(1)
      // all but the last chunk, so the frame stays incomplete
      (1 until chunkCount).foreach(_ => pub.sendNext(chunks.next()))
      sub.expectNoMessage(200.millis)

      awaitAssert(
        {
          System.gc()
          refs.asScala.count(_.get != null) should be <= 1
        },
        10.seconds,
        100.millis)

      pub.sendNext(chunks.next())
      sub.expectNext(DataFrame(payload(100000)))
      pub.sendComplete()
      sub.expectComplete()
    }

    "decode a frame in chunks of random sizes" in {
      val random = new scala.util.Random(42)
      val data = payload(3 * 1024 * 1024)
      var rest = frameBytes(data)
      val chunks = Vector.newBuilder[ByteString]
      while (rest.nonEmpty) {
        val n = 1 + random.nextInt(5000)
        chunks += ByteString.fromArray(rest.take(n).toArray)
        rest = rest.drop(n)
      }
      decode(chunks.result().iterator) shouldBe Seq(DataFrame(data))
    }

    "decode a large frame in many tiny chunks without quadratic copying" in {
      // before, the parser buffer was copied every few chunks: hundreds of GB for this input
      val data = payload(15 * 1024 * 1024)
      decode(networkChunks(frameBytes(data), 8)) shouldBe Seq(DataFrame(data))
    }
  }
}
