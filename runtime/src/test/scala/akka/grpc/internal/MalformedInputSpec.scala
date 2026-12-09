/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import akka.actor.ActorSystem
import akka.grpc.ProtobufSerializer
import akka.grpc.GrpcProtocol.GrpcProtocolReader
import akka.grpc.scaladsl.{ GrpcExceptionHandler, GrpcMarshalling }
import akka.stream.Materializer
import akka.stream.scaladsl.{ Sink, Source }
import akka.testkit.{ EventFilter, TestKit }
import akka.util.ByteString
import com.google.protobuf.InvalidProtocolBufferException
import com.typesafe.config.ConfigFactory
import io.grpc.{ Status, StatusRuntimeException }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class MalformedInputSpec
    extends TestKit(
      ActorSystem(
        "MalformedInputSpec",
        ConfigFactory.parseString("""akka.loggers = ["akka.testkit.TestEventListener"]""")))
    with AnyWordSpecLike
    with Matchers
    with ScalaFutures
    with BeforeAndAfterAll {

  private def frame(body: ByteString, flags: Int = 0): ByteString =
    ByteString(flags) ++ ByteString.fromInts(0, 0, 0, body.length) ++ body

  private val message = frame(ByteString(42))

  private def codeOf(failure: Throwable): Status.Code = {
    failure shouldBe a[StatusRuntimeException]
    failure.asInstanceOf[StatusRuntimeException].getStatus.getCode
  }

  private def strictCodeOf(body: => Any): Status.Code = codeOf(the[StatusRuntimeException] thrownBy body)

  private def streamFailure(input: ByteString*)(reader: GrpcProtocolReader): Throwable =
    Source(input.toList).via(reader.frameDecoder).runWith(Sink.ignore).failed.futureValue

  // The failure must be reported to the caller without any error being logged for it
  private def quietly[T](body: => T): T = EventFilter.error(occurrences = 0).intercept(body)

  private val failingSerializer = new ProtobufSerializer[String] {
    override def serialize(t: String): ByteString = ByteString(t)
    override def deserialize(bytes: ByteString): String = throw new InvalidProtocolBufferException("malformed")
  }
  private val stringSerializer = new ProtobufSerializer[String] {
    override def serialize(t: String): ByteString = ByteString(t)
    override def deserialize(bytes: ByteString): String = bytes.utf8String
  }
  private val mat: Materializer = Materializer.matFromSystem(system)
  private val native = GrpcProtocolNative.newReader(Identity)
  private val gzipNative = GrpcProtocolNative.newReader(Gzip)
  private val webText = GrpcProtocolWebText.newReader(Identity)

  "Gzip" should {
    "fail with INTERNAL on data that is not gzip" in {
      strictCodeOf(Gzip.uncompress(ByteString("not gzip"))) shouldBe Status.Code.INTERNAL
    }
    "fail with INTERNAL on truncated gzip data" in {
      val truncated = Gzip.compress(ByteString("hello world" * 100)).take(12)
      strictCodeOf(Gzip.uncompress(truncated)) shouldBe Status.Code.INTERNAL
    }
  }

  "The strict native decoder" should {
    "fail with INTERNAL on trailing data" in {
      strictCodeOf(native.decodeSingleFrame(message ++ ByteString(1))) shouldBe Status.Code.INTERNAL
    }
    "fail with INTERNAL on an unknown frame type" in {
      strictCodeOf(native.decodeSingleFrame(frame(ByteString(42), flags = 0x80))) shouldBe Status.Code.INTERNAL
    }
    "fail with INTERNAL on a truncated frame" in {
      strictCodeOf(native.decodeSingleFrame(message.dropRight(1))) shouldBe Status.Code.INTERNAL
    }
    "fail with MissingParameterException on an empty body" in {
      a[MissingParameterException] should be thrownBy native.decodeSingleFrame(ByteString.empty)
    }
  }

  "The strict web-text decoder" should {
    "fail with INTERNAL on invalid base64" in {
      strictCodeOf(webText.decodeSingleFrame(ByteString("!!!!"))) shouldBe Status.Code.INTERNAL
    }
  }

  "The streamed decoders" should {
    "fail with INTERNAL, without logging, on a truncated frame" in {
      codeOf(quietly(streamFailure(message.dropRight(1))(native))) shouldBe Status.Code.INTERNAL
    }
    "fail with INTERNAL, without logging, on a truncated frame header" in {
      codeOf(quietly(streamFailure(message ++ message.take(3))(native))) shouldBe Status.Code.INTERNAL
    }
    "fail with INTERNAL, without logging, on gzip data that is not gzip" in {
      codeOf(quietly(streamFailure(frame(ByteString("not gzip"), flags = 1))(gzipNative))) shouldBe Status.Code.INTERNAL
    }
    "fail with INTERNAL, without logging, on invalid base64" in {
      codeOf(quietly(streamFailure(ByteString("!!!!"))(webText))) shouldBe Status.Code.INTERNAL
      codeOf(quietly(streamFailure(ByteString("AAAA"), ByteString("!!!!"))(webText))) shouldBe Status.Code.INTERNAL
    }
  }

  "GrpcMarshalling.unmarshal" should {
    implicit val reader: GrpcProtocolReader = native
    def mappedStatus(failure: Throwable): Status.Code =
      GrpcExceptionHandler.defaultMapper(system)(failure).status.getCode

    "return the first message, without logging, when a second message follows in a streamed body" in {
      quietly(
        GrpcMarshalling
          .unmarshal(Source(List(message ++ message)))(stringSerializer, mat, reader)
          .futureValue) shouldBe "*"
    }
    "return the message of a streamed body with a single message" in {
      GrpcMarshalling
        .unmarshal(Source(List(message.take(2), message.drop(2))))(stringSerializer, mat, reader)
        .futureValue shouldBe "*"
    }
    "fail with MissingParameterException on a streamed body without a message" in {
      GrpcMarshalling
        .unmarshal(Source.empty[ByteString])(stringSerializer, mat, reader)
        .failed
        .futureValue shouldBe a[MissingParameterException]
    }
    "fail with INTERNAL, without logging, on a message that is not valid protobuf (strict)" in {
      val entity = akka.http.scaladsl.model.HttpEntity.Strict(GrpcProtocolNative.contentType, message)
      val failure =
        quietly(GrpcMarshalling.unmarshal(entity)(failingSerializer, mat, reader).failed.futureValue)
      codeOf(failure) shouldBe Status.Code.INTERNAL
      mappedStatus(failure) shouldBe Status.Code.INTERNAL
    }
    "fail with INTERNAL, without logging, on a message that is not valid protobuf (streamed)" in {
      val failure =
        quietly(GrpcMarshalling.unmarshal(Source.single(message))(failingSerializer, mat, reader).failed.futureValue)
      codeOf(failure) shouldBe Status.Code.INTERNAL
    }
    "fail the stream with INTERNAL, without logging, on a message that is not valid protobuf (streaming)" in {
      val failure = quietly(
        GrpcMarshalling
          .unmarshalStream(Source.single(message))(failingSerializer, mat, reader)
          .futureValue
          .runWith(Sink.ignore)
          .failed
          .futureValue)
      codeOf(failure) shouldBe Status.Code.INTERNAL
    }
  }

  "The default exception handler" should {
    "still log an InvalidProtocolBufferException thrown by service code" in {
      EventFilter.error(occurrences = 1).intercept {
        GrpcExceptionHandler.defaultMapper(system)(new InvalidProtocolBufferException("from service code"))
      }
    }
    "not log a malformed input failure" in {
      quietly(GrpcExceptionHandler.defaultMapper(system)(MalformedInput.exception("malformed")))
    }
  }

  "The default Java exception handler" should {
    val mapper = akka.grpc.javadsl.GrpcExceptionHandler.defaultMapper.apply(system)

    "map a StatusRuntimeException without trailers without logging" in {
      quietly(mapper(MalformedInput.exception("malformed")).status.getCode) shouldBe Status.Code.INTERNAL
    }
    "map a StatusException without logging" in {
      quietly(
        mapper(
          Status.INVALID_ARGUMENT
            .withDescription("bad")
            .asException()).status.getCode) shouldBe Status.Code.INVALID_ARGUMENT
    }
  }

  override protected def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
  }
}
