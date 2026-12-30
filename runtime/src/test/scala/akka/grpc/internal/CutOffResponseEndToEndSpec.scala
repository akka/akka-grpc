/*
 * Copyright (C) 2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._

import akka.actor.ActorSystem
import akka.grpc.GrpcClientSettings
import akka.grpc.GrpcProtocol
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.HttpEntity
import akka.http.scaladsl.model.HttpRequest
import akka.http.scaladsl.model.HttpResponse
import akka.http.scaladsl.model.http2.PeerClosedStreamException
import akka.stream.scaladsl.Source
import akka.stream.testkit.scaladsl.TestSink
import akka.testkit.TestKit
import akka.util.ByteString
import com.typesafe.config.ConfigFactory
import grpc.reflection.v1alpha.reflection._
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Span
import org.scalatest.wordspec.AnyWordSpecLike

class CutOffResponseEndToEndSpec
    extends TestKit(
      ActorSystem("CutOffResponseEndToEndSpec", ConfigFactory.parseString("akka.http.server.enable-http2 = on")))
    with AnyWordSpecLike
    with Matchers
    with ScalaFutures
    with BeforeAndAfterAll {

  implicit val patience: PatienceConfig = PatienceConfig(10.seconds, Span(100, org.scalatest.time.Millis))

  private val cut = Promise[ByteString]()

  // a failing response entity makes the server reset the stream,
  // akka-http 10.8.0 does not fail the response when the connection is closed cleanly
  private val handler: HttpRequest => Future[HttpResponse] = { request =>
    request.discardEntityBytes()
    val message = GrpcProtocolNative
      .newWriter(Identity)
      .encodeFrame(GrpcProtocol.DataFrame(ByteString(ServerReflectionResponse().toByteArray)))
      .data()
    val body = Source.single(message).concat(Source.future(cut.future))
    Future.successful(HttpResponse(entity = HttpEntity.Chunked.fromData(GrpcProtocolNative.contentType, body)))
  }

  private lazy val binding = Http().newServerAt("127.0.0.1", 0).bind(handler).futureValue

  "The akka-http client" should {
    "fail a cut-off response with a StatusRuntimeException" in {
      val client = ServerReflectionClient(
        GrpcClientSettings
          .connectToServiceAt("127.0.0.1", binding.localAddress.getPort)
          .withTls(false)
          .withBackend("akka-http"))

      try {
        val responses =
          client
            .serverReflectionInfo(Source.single(ServerReflectionRequest()))
            .runWith(TestSink[ServerReflectionResponse]())
        responses.requestNext()
        cut.failure(new RuntimeException("cut off"))

        val failure = responses.request(1).expectError()
        failure shouldBe a[StatusRuntimeException]
        val status = failure.asInstanceOf[StatusRuntimeException].getStatus
        status.getCode should be(Status.Code.UNAVAILABLE)
        status.getCause shouldBe a[PeerClosedStreamException]
      } finally client.close()
    }
  }

  override def afterAll(): Unit = TestKit.shutdownActorSystem(system)
}
