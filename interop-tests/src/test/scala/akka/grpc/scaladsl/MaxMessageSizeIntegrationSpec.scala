/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.scaladsl

import scala.concurrent.duration._

import akka.NotUsed
import akka.actor.ActorSystem
import akka.grpc.GrpcClientSettings
import akka.http.scaladsl.Http
import akka.stream.scaladsl.{ Sink, Source }
import com.typesafe.config.ConfigFactory
import example.myapp.helloworld.grpc.helloworld._
import io.grpc.{ Status, StatusException, StatusRuntimeException }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Span
import org.scalatest.wordspec.AnyWordSpec

class MaxMessageSizeIntegrationSpec extends AnyWordSpec with Matchers with BeforeAndAfterAll with ScalaFutures {
  implicit val system: ActorSystem = ActorSystem(
    "MaxMessageSizeIntegrationSpec",
    ConfigFactory.parseString("akka.grpc.server.max-inbound-message-size = 1k").withFallback(ConfigFactory.load()))

  override implicit val patienceConfig: PatienceConfig = PatienceConfig(10.seconds, Span(10, org.scalatest.time.Millis))

  private val service = new CountingGreeterServiceImpl()

  private val binding = Http().newServerAt("127.0.0.1", 0).bind(GreeterServiceHandler(service)).futureValue

  private def client(backend: String, configure: GrpcClientSettings => GrpcClientSettings = identity) = {
    val settings = GrpcClientSettings
      .connectToServiceAt("127.0.0.1", binding.localAddress.getPort)
      .withTls(false)
      .withBackend(backend)
    GreeterServiceClient(configure(settings))
  }

  private def statusCode(t: Throwable): Status.Code = t match {
    case e: StatusRuntimeException => e.getStatus.getCode
    case e: StatusException        => e.getStatus.getCode
    case other                     => fail(s"unexpected $other")
  }

  for (backend <- Seq("netty", "akka-http")) {
    s"The $backend client" should {
      "accept a message within the limits" in {
        client(backend).sayHello(HelloRequest("a" * 100)).futureValue.message should have size 104
      }

      "get RESOURCE_EXHAUSTED when the server limit is exceeded by the request" in {
        val failure = client(backend).sayHello(HelloRequest("a" * 2000)).failed.futureValue
        statusCode(failure) shouldBe Status.Code.RESOURCE_EXHAUSTED
      }

      "get RESOURCE_EXHAUSTED, not a stream reset, when the oversized request is still arriving" in {
        for (size <- Seq(1024 * 1024, 8 * 1024 * 1024)) {
          val failure = client(backend).sayHello(HelloRequest("a" * size)).failed.futureValue
          statusCode(failure) shouldBe Status.Code.RESOURCE_EXHAUSTED
        }
        client(backend).sayHello(HelloRequest("a" * 100)).futureValue.message should have size 104
      }

      "fail an open request stream at once when a message is over the limit" in {
        val sent = new java.util.concurrent.atomic.AtomicInteger
        val requests = Source(List(HelloRequest("ok"), HelloRequest("a" * 8192)))
          .concat(Source.tick(0.millis, 50.millis, HelloRequest("tick")).map { r => sent.incrementAndGet(); r })
          .mapMaterializedValue(_ => NotUsed)
        val failure = client(backend).streamHellos(requests).runWith(Sink.seq).failed.futureValue
        statusCode(failure) shouldBe Status.Code.RESOURCE_EXHAUSTED
        // the Akka HTTP client stops sending once the call is over, Netty cancels the call
        val atEnd = sent.get
        Thread.sleep(500)
        sent.get should be <= (atEnd + 1)
      }

      "fail with RESOURCE_EXHAUSTED when the response exceeds its own limit" in {
        val c = client(backend, _.withMaxInboundMessageSize(100))
        c.sayHello(HelloRequest("a" * 10)).futureValue.message should have size 14
        val failure = c.sayHello(HelloRequest("a" * 500)).failed.futureValue
        // grpc-java reports CANCELLED when the limit is hit while inflating the (gzipped) response
        val expected =
          if (backend == "netty") Set(Status.Code.RESOURCE_EXHAUSTED, Status.Code.CANCELLED)
          else Set(Status.Code.RESOURCE_EXHAUSTED)
        expected should contain(statusCode(failure))
      }
    }
  }

  override def afterAll(): Unit = {
    binding.unbind().futureValue
    system.terminate()
    super.afterAll()
  }
}
