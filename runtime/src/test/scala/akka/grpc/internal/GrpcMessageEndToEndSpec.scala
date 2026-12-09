/*
 * Copyright (C) 2018-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import scala.concurrent.duration._

import akka.NotUsed
import akka.actor.ActorSystem
import akka.grpc.GrpcClientSettings
import akka.grpc.GrpcServiceException
import akka.http.scaladsl.Http
import akka.stream.scaladsl.Sink
import akka.stream.scaladsl.Source
import com.typesafe.config.ConfigFactory
import grpc.reflection.v1alpha.reflection._
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Span
import org.scalatest.wordspec.AnyWordSpec

class GrpcMessageEndToEndSpec extends AnyWordSpec with Matchers with ScalaFutures with BeforeAndAfterAll {

  implicit val system: ActorSystem =
    ActorSystem("GrpcMessageEndToEndSpec", ConfigFactory.parseString("akka.http.server.enable-http2 = on"))
  implicit val patience: PatienceConfig = PatienceConfig(10.seconds, Span(100, org.scalatest.time.Millis))

  private val description = "größer als 5% \n 100%41 𐀁"

  private val service = new ServerReflection {
    override def serverReflectionInfo(in: Source[ServerReflectionRequest, NotUsed]) =
      Source.failed(new GrpcServiceException(Status.INTERNAL.withDescription(description)))
  }
  private lazy val binding =
    Http().newServerAt("127.0.0.1", 0).bind(ServerReflectionHandler(service)).futureValue

  "A server of this library" should {
    Seq("netty", "akka-http").foreach { backend =>
      s"send a status description that the $backend client reports as it was" in {
        val settings = GrpcClientSettings
          .connectToServiceAt("127.0.0.1", binding.localAddress.getPort)
          .withTls(false)
          .withBackend(backend)
        val client = ServerReflectionClient(settings)

        val failure =
          client.serverReflectionInfo(Source.single(ServerReflectionRequest())).runWith(Sink.head).failed.futureValue
        failure shouldBe a[StatusRuntimeException]
        val status = failure.asInstanceOf[StatusRuntimeException].getStatus
        status.getCode should be(Status.Code.INTERNAL)
        status.getDescription should startWith(description)
        client.close()
      }
    }
  }

  override def afterAll(): Unit = {
    system.terminate()
  }
}
