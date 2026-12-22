/*
 * Copyright (C) 2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.scaladsl

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.util.Try

import akka.Done
import akka.NotUsed
import akka.actor.ActorSystem
import akka.grpc.GrpcClientSettings
import akka.http.scaladsl.Http
import akka.stream.scaladsl.Source
import akka.testkit.TestKit
import com.typesafe.config.ConfigFactory
import example.myapp.helloworld.grpc.helloworld._
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.Eventually
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Millis
import org.scalatest.time.Span
import org.scalatest.wordspec.AnyWordSpecLike

class ConcurrentCallsBurstSpecNetty extends ConcurrentCallsBurstSpec("netty")
class ConcurrentCallsBurstSpecAkkaHttp extends ConcurrentCallsBurstSpec("akka-http")

abstract class ConcurrentCallsBurstSpec(backend: String)
    extends TestKit(ActorSystem(
      s"ConcurrentCallsBurstSpec-$backend",
      ConfigFactory.parseString(s"""akka.grpc.client."*".backend = "$backend" """).withFallback(ConfigFactory.load())))
    with AnyWordSpecLike
    with Matchers
    with ScalaFutures
    with Eventually
    with BeforeAndAfterAll {

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(15.seconds, Span(50, Millis))
  import system.dispatcher

  // more than the akka-http backend queues (4242) plus the concurrent streams that the server allows (256)
  private val numberOfCalls = 6000

  override protected def afterAll(): Unit = TestKit.shutdownActorSystem(system)

  /** Starts more calls than the client can queue, while the server answers none of them, and then lets the server answer. */
  private def withBurst(
      test: (GreeterServiceClient, Seq[Future[HelloReply]]) => Unit,
      whileUnanswered: GreeterServiceClient => Unit = _ => ()): Unit = {
    val release = Promise[Done]()
    val service = new CountingGreeterServiceImpl {
      override def sayHello(in: HelloRequest): Future[HelloReply] =
        if (in.name == "burst") release.future.flatMap(_ => super.sayHello(in)) else super.sayHello(in)
    }
    val binding = Http().newServerAt("127.0.0.1", 0).bind(GreeterServiceHandler(service)).futureValue
    val client = GreeterServiceClient(
      GrpcClientSettings.connectToServiceAt("127.0.0.1", binding.localAddress.getPort).withTls(false))
    try {
      // once this is answered the client knows how many concurrent streams the server allows
      client.sayHello(HelloRequest("first")).futureValue

      val calls = Vector.fill(numberOfCalls)(client.sayHello(HelloRequest("burst")))
      // a call can only complete here if the client gives up on it
      Try(Await.ready(Future.firstCompletedOf(calls), 3.seconds))
      whileUnanswered(client)
      release.success(Done)
      test(client, calls)
    } finally {
      release.trySuccess(Done)
      client.close()
      binding.terminate(1.second).futureValue
    }
  }

  private def statusCode(failure: Throwable): Status.Code =
    failure match {
      case e: StatusRuntimeException => e.getStatus.getCode
      case other                     => fail(s"Unexpected failure: $other")
    }

  s"A burst of concurrent calls - $backend" should {
    "complete every call, rejecting those that there is no room for" in withBurst { (_, calls) =>
      eventually {
        calls.count(!_.isCompleted) shouldBe 0
      }
      val failures = calls.flatMap(_.value.get.failed.toOption)
      // the Netty backend has no limit on the number of waiting calls
      if (backend == "netty") failures shouldBe empty
      else {
        failures.map(statusCode).distinct shouldBe Seq(Status.Code.RESOURCE_EXHAUSTED)
        (calls.size - failures.size) should be >= 4242
      }
    }

    "not prevent later calls" in withBurst { (client, calls) =>
      eventually {
        calls.count(!_.isCompleted) shouldBe 0
      }
      client.sayHello(HelloRequest("later")).futureValue.message shouldBe "Hi later!"
    }

    if (backend == "akka-http") {
      "cancel the request stream of a rejected call" in {
        val terminated = Promise[Done]()
        val requests: Source[HelloRequest, NotUsed] =
          Source.never[HelloRequest].watchTermination() { (_, done) =>
            terminated.completeWith(done)
            NotUsed
          }
        withBurst(
          (_, _) => (),
          whileUnanswered = client => {
            statusCode(client.itKeepsTalking(requests).failed.futureValue) shouldBe Status.Code.RESOURCE_EXHAUSTED
            terminated.future.futureValue shouldBe Done
          })
      }
    }
  }

  s"A closed client - $backend" should {
    "fail new calls and accept being closed again" in {
      val client = GreeterServiceClient(GrpcClientSettings.connectToServiceAt("127.0.0.1", 1).withTls(false))
      client.close().futureValue
      val failure = client.sayHello(HelloRequest("late")).failed.futureValue
      if (backend == "akka-http") statusCode(failure) shouldBe Status.Code.UNAVAILABLE
      client.close().futureValue
    }
  }
}
