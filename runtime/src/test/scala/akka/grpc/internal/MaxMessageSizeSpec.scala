/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import akka.actor.ActorSystem
import akka.grpc.GrpcProtocol.{ DataFrame, Frame }
import akka.stream.scaladsl.{ Keep, Source }
import akka.stream.testkit.scaladsl.{ TestSink, TestSource }
import akka.testkit.TestKit
import akka.util.ByteString
import akka.grpc.GrpcServiceException
import io.grpc.Status
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration._

class MaxMessageSizeSpec extends TestKit(ActorSystem("MaxMessageSizeSpec")) with AnyWordSpecLike with Matchers {

  private val limit = 100

  private def frameBytes(codec: Codec, payload: ByteString): ByteString =
    AbstractGrpcProtocol.encodeFrameData(codec.compress(payload), codec.isCompressed, isTrailer = false)

  private def expectResourceExhausted(t: Throwable): Unit = t match {
    case s: GrpcServiceException => s.status.getCode shouldBe Status.Code.RESOURCE_EXHAUSTED
    case other                   => fail(s"unexpected $other")
  }

  // The error must reach the caller at once, while the request is still open, and the decoder must
  // keep reading the rest of it: cancelling upstream makes Akka HTTP reset the stream.
  private def expectFailureThenDrain(chunks: List[ByteString], codec: Codec = Identity): Unit = {
    val padding = List.fill(200)(ByteString(1, 2, 3))
    val all = chunks ++ padding
    val consumed = new AtomicInteger
    val (complete, sub) = Source(all)
      .map { c => consumed.incrementAndGet(); c }
      .concatMat(Source.maybe[ByteString])(Keep.right)
      .via(GrpcProtocolNative.newReader(codec, limit).frameDecoder)
      .toMat(TestSink[Frame]())(Keep.both)
      .run()
    sub.request(1)
    // no element before the error, even though a valid frame may follow the bad header
    expectResourceExhausted(sub.expectError())
    awaitAssert(consumed.get shouldBe all.size, 5.seconds, 50.millis)
    complete.success(None)
  }

  "A gRPC reader with a max message size" should {
    val reader = GrpcProtocolNative.newReader(Identity, limit)

    "cancel the response instead of draining it, in a client reader" in {
      val cancelled = new java.util.concurrent.atomic.AtomicBoolean
      val consumed = new AtomicInteger
      val chunks = ByteString(0, 0, 0, 0x10, 0) :: List.fill(200)(ByteString(1, 2, 3))
      val sub = Source(chunks)
        .map { c => consumed.incrementAndGet(); c }
        .concat(Source.maybe[ByteString])
        .via(GrpcProtocolNative.newClientReader(Identity, limit).frameDecoder)
        .runWith(TestSink[Frame]())
      expectResourceExhausted(sub.request(1).expectError())
      Thread.sleep(300)
      cancelled.set(consumed.get < chunks.size)
      cancelled.get shouldBe true
    }

    "stop discarding a rejected request after the grace period" in {
      val decoder = new AbstractGrpcProtocol.GrpcFramingDecoderStage(
        Identity,
        (_, bytes) => DataFrame(bytes),
        limit,
        drainRejected = true,
        drainGracePeriod = 300.millis)
      val (pub, sub) = TestSource[ByteString]().via(decoder).toMat(TestSink[Frame]())(Keep.both).run()
      sub.request(1)
      pub.sendNext(ByteString(0, 0, 0, 0x10, 0))
      expectResourceExhausted(sub.expectError())
      pub.expectNoMessage(100.millis) // still draining, not cancelled
      pub.sendNext(ByteString(1, 2, 3))
      pub.expectCancellation()
    }

    "reject a non-positive max message size" in {
      an[IllegalArgumentException] should be thrownBy GrpcProtocolNative.newReader(Identity, 0)
      an[IllegalArgumentException] should be thrownBy GrpcProtocolNative.newReader(Identity, -1)
    }

    "be cached per codec and size" in {
      (GrpcProtocolNative.newReader(Identity, limit) should be).theSameInstanceAs(reader)
      GrpcProtocolNative.newReader(Identity, limit + 1) should not be theSameInstanceAs(reader)
      (GrpcProtocolNative.newReader(Identity) should be).theSameInstanceAs(GrpcProtocolNative.newReader(Identity))
    }

    "accept a message of exactly the limit" in {
      val payload = ByteString(new Array[Byte](limit))
      Source
        .single(frameBytes(Identity, payload))
        .via(reader.frameDecoder)
        .runWith(TestSink[Frame]())
        .request(1)
        .expectNext(DataFrame(payload))
        .expectComplete()
    }

    "fail at once on an oversized frame and discard the rest of the stream" in {
      val header = ByteString(0, 0, 0, 0x10, 0) // declares 4096 bytes
      expectFailureThenDrain(List(header ++ ByteString(new Array[Byte](50)), ByteString(new Array[Byte](2000))))
    }

    // 0x80000000 and 0xFFFFFFFF read as negative Ints
    for ((name, lengthBytes) <- Seq(
        "0x80000000" -> Array(0x80, 0, 0, 0),
        "0xFFFFFFFF" -> Array(0xff, 0xff, 0xff, 0xff))) {
      val header = ByteString(0) ++ ByteString(lengthBytes.map(_.toByte))

      s"fail on a negative declared length $name, emitting no frame even when a valid frame follows" in {
        val body = ByteString(1, 2, 3, 4, 5, 6, 7, 8)
        expectFailureThenDrain(List(header ++ body, frameBytes(Identity, ByteString("ok"))))
      }

      s"reject a negative declared length $name in the strict decoder" in {
        val e = intercept[GrpcServiceException](reader.decodeSingleFrame(header ++ ByteString(1, 2, 3, 4, 5, 6, 7, 8)))
        expectResourceExhausted(e)
      }
    }

    "fail when a gzip frame inflates beyond the limit" in {
      val gzReader = GrpcProtocolNative.newReader(Gzip, limit)
      val bomb = ByteString(new Array[Byte](limit * 100))
      val bytes = frameBytes(Gzip, bomb)
      bytes.size should be < limit
      val probe = Source.single(bytes).via(gzReader.frameDecoder).runWith(TestSink[Frame]())
      expectResourceExhausted(probe.request(1).expectError())
    }

    "stop inflating at the limit, without reading the whole gzip stream" in {
      val gzReader = GrpcProtocolNative.newReader(Gzip, limit)
      // truncated, so inflating all of it would fail with EOFException, not RESOURCE_EXHAUSTED
      val truncatedBomb = Gzip.compress(ByteString(new Array[Byte](4 * 1024 * 1024))).take(700)
      val bytes = AbstractGrpcProtocol.encodeFrameData(truncatedBomb, true, isTrailer = false)
      val probe = Source.single(bytes).via(gzReader.frameDecoder).runWith(TestSink[Frame]())
      expectResourceExhausted(probe.request(1).expectError())
    }

    "discard the rest of the stream after a gzip frame that inflates beyond the limit" in {
      val bomb =
        AbstractGrpcProtocol.encodeFrameData(Gzip.compress(ByteString(new Array[Byte](limit * 10))), true, false)
      val later = AbstractGrpcProtocol.encodeFrameData(Gzip.compress(ByteString("ok")), true, false)
      expectFailureThenDrain(List(bomb, later, ByteString(new Array[Byte](50))), Gzip)
    }

    "count all members of a multi-member gzip stream against the limit" in {
      val gzReader = GrpcProtocolNative.newReader(Gzip, limit)
      val twoMembers =
        Gzip.compress(ByteString(new Array[Byte](60))) ++ Gzip.compress(ByteString(new Array[Byte](60))) // 120 > 100
      val bytes = AbstractGrpcProtocol.encodeFrameData(twoMembers, true, isTrailer = false)
      val probe = Source.single(bytes).via(gzReader.frameDecoder).runWith(TestSink[Frame]())
      expectResourceExhausted(probe.request(1).expectError())
    }

    "discard an oversized frame arriving one byte per chunk, along with a valid frame after it" in {
      val header = ByteString(0, 0, 0, 0x10, 0)
      val rest = header ++ ByteString(new Array[Byte](3000)) ++ frameBytes(Identity, ByteString("ok"))
      expectFailureThenDrain(rest.map(b => ByteString(b)).toList)
    }

    "reject an oversized frame in the strict decoder" in {
      val e = intercept[GrpcServiceException](
        reader.decodeSingleFrame(frameBytes(Identity, ByteString(new Array[Byte](limit + 1)))))
      expectResourceExhausted(e)
    }

    "apply to gRPC-web-text frames" in {
      val webReader = GrpcProtocolWebText.newReader(Identity, limit)
      val writer = GrpcProtocolWebText.newWriter(Identity)
      def encoded(size: Int) = writer.encodeFrame(DataFrame(ByteString(new Array[Byte](size)))).data

      Source.single(encoded(limit)).via(webReader.frameDecoder).runWith(TestSink[Frame]()).request(1).expectNextN(1)
      val probe = Source.single(encoded(limit + 1)).via(webReader.frameDecoder).runWith(TestSink[Frame]())
      expectResourceExhausted(probe.request(1).expectError())
    }
  }
}
