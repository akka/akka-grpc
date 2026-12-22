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
import akka.actor.ActorSystem
import akka.grpc.GrpcClientSettings
import akka.http.scaladsl.Http
import akka.testkit.TestKit
import com.typesafe.config.ConfigFactory
import example.myapp.helloworld.grpc.helloworld._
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

  // more than the akka-http backend queues (4242) plus the concurrent streams that the server allows
  private val numberOfCalls = 6000

  override protected def afterAll(): Unit = TestKit.shutdownActorSystem(system)

  /** Starts more calls than the client can queue, while the server answers none of them, and then lets the server answer. */
  private def withBurst(test: (GreeterServiceClient, Seq[Future[HelloReply]]) => Unit): Unit = {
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
      release.success(Done)
      test(client, calls)
    } finally {
      release.trySuccess(Done)
      client.close()
      binding.terminate(1.second).futureValue
    }
  }

  s"A burst of concurrent calls - $backend" should {
    "complete every call" in withBurst { (_, calls) =>
      eventually {
        calls.count(!_.isCompleted) shouldBe 0
      }
    }

    "not prevent later calls" in withBurst { (client, _) =>
      client.sayHello(HelloRequest("later")).futureValue.message shouldBe "Hi later!"
    }
  }
}
