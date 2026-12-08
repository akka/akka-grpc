/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import akka.actor.ActorSystem
import akka.grpc.scaladsl.GrpcExceptionHandler
import akka.grpc.GrpcProtocol.{ DataFrame, Frame, GrpcProtocolReader, TrailerFrame }
import akka.http.scaladsl.model.headers.RawHeader
import akka.stream.scaladsl.{ Sink, Source }
import akka.testkit.{ EventFilter, TestKit }
import com.typesafe.config.ConfigFactory
import akka.util.ByteString
import io.grpc.{ Status, StatusRuntimeException }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }
import org.scalatest.wordspec.AnyWordSpecLike

class GrpcProtocolWebSpec
    extends TestKit(
      ActorSystem(
        "GrpcProtocolWebSpec",
        ConfigFactory.parseString("""akka.loggers = ["akka.testkit.TestEventListener"]""")))
    with AnyWordSpecLike
    with Matchers
    with ScalaFutures
    with BeforeAndAfterAll {

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(5, Seconds), interval = Span(10, Millis))

  private def frame(flags: Int, body: ByteString): ByteString =
    ByteString(flags) ++ ByteString.fromInts(0, 0, 0, body.length) ++ body

  private val trailerBody = ByteString("grpc-status:0\r\ngrpc-message:ok\r\n")
  private val reader: GrpcProtocolReader = GrpcProtocolWeb.newReader(Identity)

  private def frames(input: ByteString*): Seq[Frame] =
    Source(input.toList).via(reader.frameDecoder).runWith(Sink.seq).futureValue

  "The grpc-web reader" should {
    "decode a data frame" in {
      frames(frame(0x00, ByteString("data"))) shouldBe Seq(DataFrame(ByteString("data")))
    }

    "decode a trailer frame, flagged 0x80" in {
      frames(frame(0x00, ByteString("data")) ++ frame(0x80, trailerBody)) shouldBe Seq(
        DataFrame(ByteString("data")),
        TrailerFrame(List(RawHeader("grpc-status", "0"), RawHeader("grpc-message", "ok"))))
    }

    "decode a trailer frame written by the writer" in {
      val written = GrpcProtocolWeb.newWriter(Identity).encodeFrame(TrailerFrame(List(RawHeader("grpc-status", "0"))))
      frames(written.data) shouldBe Seq(TrailerFrame(List(RawHeader("grpc-status", "0"))))
    }

    "decode a compressed trailer frame, flagged 0x81" in {
      val gzipReader = GrpcProtocolWeb.newReader(Gzip)
      val compressed = frame(0x81, Gzip.compress(trailerBody))
      Source.single(compressed).via(gzipReader.frameDecoder).runWith(Sink.seq).futureValue shouldBe Seq(
        TrailerFrame(List(RawHeader("grpc-status", "0"), RawHeader("grpc-message", "ok"))))
    }

    "decode an empty trailer frame" in {
      frames(frame(0x80, ByteString.empty)) shouldBe Seq(TrailerFrame(Nil))
    }

    "decode a trailer frame split over chunks" in {
      val bytes = frame(0x80, trailerBody)
      frames(bytes.take(3), bytes.slice(3, 9), bytes.drop(9)) shouldBe Seq(
        TrailerFrame(List(RawHeader("grpc-status", "0"), RawHeader("grpc-message", "ok"))))
    }

    "decode a trailer frame of the text variant" in {
      val textReader = GrpcProtocolWebText.newReader(Identity)
      val encoded = frame(0x00, ByteString("data")).encodeBase64 ++ frame(0x80, trailerBody).encodeBase64
      Source.single(encoded).via(textReader.frameDecoder).runWith(Sink.seq).futureValue shouldBe Seq(
        DataFrame(ByteString("data")),
        TrailerFrame(List(RawHeader("grpc-status", "0"), RawHeader("grpc-message", "ok"))))
    }

    def failsWith(description: String, chunks: ByteString*) = {
      val failure = Source(chunks.toList).via(reader.frameDecoder).runWith(Sink.ignore).failed.futureValue
      failure shouldBe a[StatusRuntimeException]
      val status = failure.asInstanceOf[StatusRuntimeException].getStatus
      status.getCode shouldBe Status.Code.INTERNAL
      status.getDescription shouldBe description
    }

    "fail with INTERNAL on a malformed trailer" in {
      val malformed = "Malformed trailer in gRPC-web frame"
      failsWith(malformed, frame(0x80, ByteString("no colon here\r\n")))
      failsWith(malformed, frame(0x80, ByteString("a:1\nb:2\r\n")))
      failsWith(malformed, frame(0x80, ByteString("a:1")))
      failsWith(malformed, frame(0x80, ByteString("a:1\r\n\r\nb:2\r\n")))
      failsWith(malformed, frame(0x80, ByteString("bad name:1\r\n")))
    }

    "fail with INTERNAL on reserved flags" in {
      val reserved = "Cannot read unknown frame"
      failsWith(reserved, frame(0x02, ByteString("data")))
      failsWith(reserved, frame(0x40, ByteString("data")))
      failsWith(reserved, frame(0xc0, trailerBody))
    }

    "fail a data-only stream quietly and with a description when it contains a trailer frame" in {
      EventFilter.error(occurrences = 0).intercept {
        val failure =
          Source.single(frame(0x80, trailerBody)).via(reader.dataFrameDecoder).runWith(Sink.ignore).failed.futureValue
        failure shouldBe a[StatusRuntimeException]
        failure.asInstanceOf[StatusRuntimeException].getStatus.getDescription shouldBe
        "Cannot read unknown frame"
        val trailers = GrpcExceptionHandler.defaultMapper(system)(failure)
        trailers.status.getCode shouldBe Status.Code.INTERNAL
      }
    }

    "reject reserved flags and trailer frames in the strict decoder" in {
      Seq(0x80, 0x02, 0x40).foreach { flags =>
        val e = intercept[Exception](reader.decodeSingleFrame(frame(flags, ByteString("data"))))
        e.getMessage should include("Cannot read unknown frame")
      }
      reader.decodeSingleFrame(frame(0x00, ByteString("data"))) shouldBe ByteString("data")
    }
  }

  override protected def afterAll(): Unit = TestKit.shutdownActorSystem(system)
}
