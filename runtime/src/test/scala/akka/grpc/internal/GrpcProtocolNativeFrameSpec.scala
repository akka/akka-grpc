/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import akka.actor.ActorSystem
import akka.grpc.GrpcProtocol.DataFrame
import akka.stream.scaladsl.{ Sink, Source }
import akka.testkit.TestKit
import akka.util.ByteString
import io.grpc.{ Status, StatusRuntimeException }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }
import org.scalatest.wordspec.AnyWordSpecLike

class GrpcProtocolNativeFrameSpec
    extends TestKit(ActorSystem("GrpcProtocolNativeFrameSpec"))
    with AnyWordSpecLike
    with Matchers
    with ScalaFutures
    with BeforeAndAfterAll {

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(5, Seconds), interval = Span(10, Millis))

  private def frame(flags: Int, body: ByteString): ByteString =
    ByteString(flags) ++ ByteString.fromInts(0, 0, 0, body.length) ++ body

  private val reader = GrpcProtocolNative.newReader(Identity)

  "The native reader" should {
    "decode a data frame" in {
      Source
        .single(frame(0x00, ByteString("data")))
        .via(reader.frameDecoder)
        .runWith(Sink.seq)
        .futureValue shouldBe Seq(DataFrame(ByteString("data")))
    }

    def fails(codec: Codec, chunks: ByteString*) = {
      val failure =
        Source(chunks.toList)
          .via(GrpcProtocolNative.newReader(codec).frameDecoder)
          .runWith(Sink.ignore)
          .failed
          .futureValue
      failure shouldBe a[StatusRuntimeException]
      val status = failure.asInstanceOf[StatusRuntimeException].getStatus
      status.getCode shouldBe Status.Code.INTERNAL
      status.getDescription shouldBe "Cannot read unknown frame"
    }

    "fail with INTERNAL on a frame with the reserved 0x80 flag" in {
      fails(Identity, frame(0x80, ByteString("data")))
    }

    "fail with INTERNAL on an empty frame with a reserved flag" in {
      fails(Identity, frame(0x80, ByteString.empty))
    }

    "fail on a reserved flag before decompressing, whatever the body" in {
      fails(Gzip, frame(0x81, ByteString("not gzip")))
    }

    "fail on a reserved flag in the 0x02 to 0x40 range" in {
      fails(Identity, frame(0x02, ByteString("data")))
      fails(Identity, frame(0x40, ByteString("data")))
    }

    "fail on a reserved flag in a frame split over chunks" in {
      val bytes = frame(0x80, ByteString("data"))
      fails(Identity, bytes.take(3), bytes.drop(3))
    }

    "reject reserved flags in the strict decoder" in {
      Seq(0x80, 0x02, 0x40).foreach { flags =>
        val e = intercept[Exception](reader.decodeSingleFrame(frame(flags, ByteString("data"))))
        e.getMessage should include("Cannot read unknown frame")
      }
      reader.decodeSingleFrame(frame(0x00, ByteString("data"))) shouldBe ByteString("data")
    }
  }

  override protected def afterAll(): Unit = TestKit.shutdownActorSystem(system)
}
