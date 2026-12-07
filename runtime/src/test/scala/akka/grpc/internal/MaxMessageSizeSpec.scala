/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import akka.actor.ActorSystem
import akka.grpc.GrpcProtocol.{ DataFrame, Frame }
import akka.stream.scaladsl.Source
import akka.stream.testkit.scaladsl.TestSink
import akka.testkit.TestKit
import akka.util.ByteString
import akka.grpc.GrpcServiceException
import io.grpc.Status
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class MaxMessageSizeSpec extends TestKit(ActorSystem("MaxMessageSizeSpec")) with AnyWordSpecLike with Matchers {

  private val limit = 100

  private def frameBytes(codec: Codec, payload: ByteString): ByteString =
    AbstractGrpcProtocol.encodeFrameData(codec.compress(payload), codec.isCompressed, isTrailer = false)

  private def expectResourceExhausted(t: Throwable): Unit = t match {
    case s: GrpcServiceException => s.status.getCode shouldBe Status.Code.RESOURCE_EXHAUSTED
    case other                   => fail(s"unexpected $other")
  }

  "A gRPC reader with a max message size" should {
    val reader = GrpcProtocolNative.newReader(Identity, limit)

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

    "fail on a declared length over the limit without waiting for the body" in {
      // only the header is sent, the stream never completes
      val header = ByteString(0, 0, 0, 0x10, 0) // declares 4096 bytes
      val probe = Source(List(header)).concat(Source.maybe).via(reader.frameDecoder).runWith(TestSink[Frame]())
      expectResourceExhausted(probe.request(1).expectError())
    }

    "fail on a negative declared length" in {
      val header = ByteString(0, 0xff.toByte, 0xff.toByte, 0xff.toByte, 0xff.toByte)
      val probe = Source.single(header).via(reader.frameDecoder).runWith(TestSink[Frame]())
      expectResourceExhausted(probe.request(1).expectError())
    }

    "fail when a gzip frame inflates beyond the limit" in {
      val gzReader = GrpcProtocolNative.newReader(Gzip, limit)
      val bomb = ByteString(new Array[Byte](limit * 100))
      val bytes = frameBytes(Gzip, bomb)
      bytes.size should be < limit
      val probe = Source.single(bytes).via(gzReader.frameDecoder).runWith(TestSink[Frame]())
      expectResourceExhausted(probe.request(1).expectError())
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
