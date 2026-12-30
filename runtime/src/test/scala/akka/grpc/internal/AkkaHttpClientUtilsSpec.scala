/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._
import akka.Done
import akka.actor.ActorSystem
import akka.http.scaladsl.model._
import akka.http.scaladsl.model.HttpEntity.Strict
import akka.http.scaladsl.model.StatusCodes._
import akka.http.scaladsl.model.headers.RawHeader
import akka.stream.Materializer
import akka.stream.scaladsl.{ Keep, Sink, Source }
import akka.stream.testkit.scaladsl.TestSink
import akka.testkit.TestKit
import akka.util.ByteString
import com.typesafe.config.ConfigFactory
import io.grpc.{ Metadata, Status, StatusRuntimeException }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Span
import org.scalatest.wordspec.AnyWordSpecLike

import scala.concurrent.ExecutionContext

class AkkaHttpClientUtilsSpec
    extends TestKit(ActorSystem("AkkaHttpClientUtilsSpec"))
    with AnyWordSpecLike
    with Matchers
    with ScalaFutures
    with BeforeAndAfterAll {

  implicit val ec: ExecutionContext = system.dispatcher
  implicit val patience: PatienceConfig =
    PatienceConfig(5.seconds, Span(100, org.scalatest.time.Millis))

  private val bytesDeserializer = new akka.grpc.ProtobufSerializer[ByteString] {
    override def serialize(t: ByteString): ByteString = t
    override def deserialize(bytes: ByteString): ByteString = bytes
  }

  "The conversion from HttpResponse to Source" should {
    "read the response entity when the response encoding is not supported" in {
      val requestUri = Uri("https://example.com/GuestExeSample/GrpcHello")
      val read = Promise[Done]()
      val body = Source.single(ByteString("body")).map { bytes =>
        read.trySuccess(Done)
        bytes
      }
      val response = Future.successful(
        HttpResponse(
          OK,
          RawHeader("grpc-encoding", "unsupported") :: Nil,
          HttpEntity.Chunked.fromData(GrpcProtocolNative.contentType, body)))

      AkkaHttpClientUtils.responseToSource(requestUri, response, null, false).run().failed.futureValue
      read.future.futureValue shouldBe Done
    }

    "fail a response larger than the max message size with RESOURCE_EXHAUSTED" in {
      val requestUri = Uri("https://example.com/GuestExeSample/GrpcHello")
      val frame = AbstractGrpcProtocol.encodeFrameData(ByteString(new Array[Byte](200)), false, false)
      val response = Future.successful(
        HttpResponse(
          OK,
          entity = HttpEntity.Chunked(
            GrpcProtocolNative.contentType,
            Source(
              List(HttpEntity.Chunk(frame), HttpEntity.LastChunk(trailer = List(RawHeader("grpc-status", "0"))))))))

      val failure =
        AkkaHttpClientUtils
          .responseToSource(requestUri, response, bytesDeserializer, false, 100)
          .run()
          .failed
          .futureValue
      failure.asInstanceOf[io.grpc.StatusRuntimeException].getStatus.getCode shouldBe Status.Code.RESOURCE_EXHAUSTED
    }

    "fail a response entity that is cut off with UNAVAILABLE" in {
      val requestUri = Uri("https://example.com/GuestExeSample/GrpcHello")
      val frame = AbstractGrpcProtocol.encodeFrameData(ByteString("message"), false, false)
      val cause = new RuntimeException("cut off")

      def expectCutOff(received: List[ByteString], streamingResponse: Boolean): Unit = {
        // not concat with a failed source, which would fail before the data is read
        val chunks =
          Source(received.map(Right(_)) :+ Left(cause)).map(data => HttpEntity.Chunk(data.fold(throw _, identity)))
        val response =
          Future.successful(HttpResponse(OK, entity = HttpEntity.Chunked(GrpcProtocolNative.contentType, chunks)))
        val (metadata, probe) = AkkaHttpClientUtils
          .responseToSource(requestUri, response, bytesDeserializer, streamingResponse)
          .toMat(TestSink[ByteString]())(Keep.both)
          .run()
        probe.request(10)

        withClue(s"received $received, streaming $streamingResponse") {
          if (received.contains(frame)) probe.expectNext(ByteString("message"))
          val failure = probe.expectError()
          failure shouldBe a[StatusRuntimeException]
          val status = failure.asInstanceOf[StatusRuntimeException].getStatus
          status.getCode shouldBe Status.Code.UNAVAILABLE
          status.getCause shouldBe cause
          status.getDescription should include("The response was not completed")
          status.getDescription should include("example.com")
          metadata.futureValue.trailers.futureValue.asList shouldBe empty
        }
      }

      val nothing = Nil
      val partOfMessage = List(frame.take(3))
      Seq(true, false).foreach { streamingResponse =>
        expectCutOff(nothing, streamingResponse)
        expectCutOff(partOfMessage, streamingResponse)
      }
      // only streaming: a unary call succeeds once it has the message, without waiting for the status
      expectCutOff(List(frame), streamingResponse = true)
    }

    "not let the missing grpc-status of a cut-off response win over UNAVAILABLE" in {
      // makes the interpreter yield between events, so that the two failures can overtake each other
      val yielding = ActorSystem(
        "AkkaHttpClientUtilsSpecYielding",
        ConfigFactory.parseString("akka.stream.materializer.sync-processing-limit = 1"))
      try {
        val mat = Materializer(yielding)
        val failures = (1 to 500).map { _ =>
          val chunks = Source
            .single(Right(ByteString.empty))
            .concat(Source.single(Left(new RuntimeException("cut off"))))
            .map(data => HttpEntity.Chunk(data.fold(throw _, identity)))
          val response =
            Future.successful(HttpResponse(OK, entity = HttpEntity.Chunked(GrpcProtocolNative.contentType, chunks)))
          AkkaHttpClientUtils
            .responseToSource(Uri("https://example.com/Service/Method"), response, bytesDeserializer, true)(
              yielding.dispatcher,
              mat)
            .runWith(Sink.ignore)(mat)
            .failed
            .futureValue
        }
        failures.map(_.asInstanceOf[StatusRuntimeException].getStatus.getCode).distinct shouldBe Seq(
          Status.Code.UNAVAILABLE)
      } finally TestKit.shutdownActorSystem(yielding)
    }

    "fail a chunked response that ends without grpc-status" in {
      val frame = AbstractGrpcProtocol.encodeFrameData(ByteString("message"), false, false)
      val chunks = Source.single(HttpEntity.Chunk(frame))
      val response =
        Future.successful(HttpResponse(OK, entity = HttpEntity.Chunked(GrpcProtocolNative.contentType, chunks)))

      val failure = AkkaHttpClientUtils
        .responseToSource(Uri("https://example.com/Service/Method"), response, bytesDeserializer, true)
        .runWith(Sink.ignore)
        .failed
        .futureValue
      failure.asInstanceOf[StatusRuntimeException].getStatus.getCode shouldBe Status.Code.UNKNOWN
    }

    "succeed a unary call whose response is cut off after the message" in {
      val frame = AbstractGrpcProtocol.encodeFrameData(ByteString("message"), false, false)
      val chunks = Source(List(Right(frame), Left(new RuntimeException("cut off")))).map(data =>
        HttpEntity.Chunk(data.fold(throw _, identity)))
      val response =
        Future.successful(HttpResponse(OK, entity = HttpEntity.Chunked(GrpcProtocolNative.contentType, chunks)))

      AkkaHttpClientUtils
        .responseToSource(Uri("https://example.com/GuestExeSample/GrpcHello"), response, bytesDeserializer, false)
        .runWith(Sink.head)
        .futureValue shouldBe ByteString("message")
    }

    "map a strict 404 response to a failed stream" in {
      val requestUri = Uri("https://example.com/GuestExeSample/GrpcHello")
      val response =
        Future.successful(HttpResponse(NotFound, entity = Strict(GrpcProtocolNative.contentType, ByteString.empty)))
      val source = AkkaHttpClientUtils.responseToSource(requestUri, response, null, false)

      val failure = source.run().failed.futureValue
      failure shouldBe a[StatusRuntimeException]
      // https://github.com/grpc/grpc/blob/master/doc/http-grpc-status-mapping.md
      failure.asInstanceOf[StatusRuntimeException].getStatus.getCode should be(Status.Code.UNIMPLEMENTED)
    }

    "map a strict 200 response with non-0 gRPC error code to a failed stream" in {
      val requestUri = Uri("https://example.com/GuestExeSample/GrpcHello")
      val responseHeaders = RawHeader("grpc-status", "9") ::
        RawHeader("custom-key", "custom-value-in-header") ::
        RawHeader("custom-key-bin", ByteString("custom-trailer-value").encodeBase64.utf8String) ::
        Nil
      val response =
        Future.successful(HttpResponse(OK, responseHeaders, Strict(GrpcProtocolNative.contentType, ByteString.empty)))
      val source = AkkaHttpClientUtils.responseToSource(requestUri, response, null, false)

      val failure = source.run().failed.futureValue
      failure shouldBe a[StatusRuntimeException]
      failure.asInstanceOf[StatusRuntimeException].getStatus.getCode should be(Status.Code.FAILED_PRECONDITION)
      failure.asInstanceOf[StatusRuntimeException].getTrailers.get(key) should be("custom-value-in-header")
      failure.asInstanceOf[StatusRuntimeException].getTrailers.get(keyBin) should be(ByteString("custom-trailer-value"))
    }

    "map a malformed grpc-status to UNKNOWN, keeping the grpc-message and the metadata" in {
      Seq("abc", "", "+0", "-0", "-1", "17", "100", "1.5", "99999999999").foreach { malformed =>
        val requestUri = Uri("https://example.com/GuestExeSample/GrpcHello")
        val headers = List(
          RawHeader("grpc-status", malformed),
          RawHeader("grpc-message", "bo%C3%B6m"),
          RawHeader("custom-key", "custom-value-in-header"))
        val response =
          Future.successful(HttpResponse(OK, headers, Strict(GrpcProtocolNative.contentType, ByteString.empty)))

        val failure = AkkaHttpClientUtils.responseToSource(requestUri, response, null, false).run().failed.futureValue
        withClue(malformed) {
          failure shouldBe a[StatusRuntimeException]
          val exception = failure.asInstanceOf[StatusRuntimeException]
          exception.getStatus.getCode should be(Status.Code.UNKNOWN)
          exception.getStatus.getDescription should include(s"Malformed grpc-status: $malformed: bo\u00f6m")
          exception.getStatus.getDescription should include("example.com")
          exception.getTrailers.get(key) should be("custom-value-in-header")
        }
      }
    }

    "treat grpc-status 00 as success" in {
      val requestUri = Uri("https://example.com/GuestExeSample/GrpcHello")
      val response = Future.successful(
        HttpResponse(
          OK,
          List(RawHeader("grpc-status", "00")),
          Strict(GrpcProtocolNative.contentType, ByteString.empty)))

      AkkaHttpClientUtils.responseToSource(requestUri, response, null, false).run().futureValue shouldBe Done
    }

    "map a malformed grpc-status in the trailers of a chunked response to UNKNOWN" in {
      val requestUri = Uri("https://example.com/GuestExeSample/GrpcHello")
      val trailer = List(RawHeader("grpc-status", "abc"), RawHeader("grpc-message", "boom"))
      val response = Future.successful(
        HttpResponse(
          OK,
          entity =
            HttpEntity.Chunked(GrpcProtocolNative.contentType, Source.single(HttpEntity.LastChunk(trailer = trailer)))))

      val failure = AkkaHttpClientUtils.responseToSource(requestUri, response, null, false).run().failed.futureValue
      failure shouldBe a[StatusRuntimeException]
      val exception = failure.asInstanceOf[StatusRuntimeException]
      exception.getStatus.getCode should be(Status.Code.UNKNOWN)
      exception.getStatus.getDescription should include("Malformed grpc-status: abc: boom")
    }

    "decode a percent-encoded grpc-message in the description" in {
      def raw(text: String): String =
        new String(text.getBytes(java.nio.charset.StandardCharsets.UTF_8), java.nio.charset.StandardCharsets.ISO_8859_1)
      val requestUri = Uri("https://example.com/GuestExeSample/GrpcHello")
      val unencoded = "Fehler: gr\u00f6\u00dfer als 5% \n \ud800\udc01"
      Seq(
        // as the server of this library sends it
        new akka.grpc.scaladsl.headers.`Status-Message`(unencoded).value() -> unencoded,
        "a%20b" -> "a b",
        // decoded once, not twice
        "100%2541" -> "100%41",
        // raw UTF-8 from a server that does not encode, as akka-http gives it: one char per byte
        raw("gr\u00f6\u00dfer als 5% x") -> "gr\u00f6\u00dfer als 5% x",
        raw("gr\u00f6\u00dfer") -> "gr\u00f6\u00dfer",
        // a broken escape is kept as it is
        "100%zz" -> "100%zz").foreach {
        case (encoded, expected) =>
          val headers = List(RawHeader("grpc-status", "9"), RawHeader("grpc-message", encoded))
          val response =
            Future.successful(HttpResponse(OK, headers, Strict(GrpcProtocolNative.contentType, ByteString.empty)))

          val failure = AkkaHttpClientUtils.responseToSource(requestUri, response, null, false).run().failed.futureValue
          withClue(encoded) {
            failure.asInstanceOf[StatusRuntimeException].getStatus.getDescription should startWith(expected)
          }
      }
    }

    "map a strict 200 response with non-0 gRPC error code with a trailer to a failed stream with trailer metadata" in {
      val requestUri = Uri("https://example.com/GuestExeSample/GrpcHello")
      val responseHeaders = List(RawHeader("grpc-status", "9"))
      val responseTrailers = Trailer(
        RawHeader("custom-key", "custom-trailer-value") ::
        RawHeader("custom-key-bin", ByteString("custom-trailer-value").encodeBase64.utf8String) ::
        Nil)
      val response = Future.successful(
        new HttpResponse(
          OK,
          responseHeaders,
          Map.empty[AttributeKey[_], Any].updated(AttributeKeys.trailer, responseTrailers),
          Strict(GrpcProtocolNative.contentType, ByteString.empty),
          HttpProtocols.`HTTP/1.1`))
      val source = AkkaHttpClientUtils.responseToSource(requestUri, response, null, false)

      val failure = source.run().failed.futureValue
      failure shouldBe a[StatusRuntimeException]
      failure.asInstanceOf[StatusRuntimeException].getStatus.getCode should be(Status.Code.FAILED_PRECONDITION)
      failure.asInstanceOf[StatusRuntimeException].getTrailers should not be null
      failure.asInstanceOf[StatusRuntimeException].getTrailers.get(key) should be("custom-trailer-value")
      failure.asInstanceOf[StatusRuntimeException].getTrailers.get(keyBin) should be(ByteString("custom-trailer-value"))
    }

    lazy val key = Metadata.Key.of("custom-key", Metadata.ASCII_STRING_MARSHALLER)
    lazy val keyBin = Metadata.Key.of("custom-key-bin", Metadata.BINARY_BYTE_MARSHALLER)
  }

  override protected def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
  }
}
