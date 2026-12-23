/*
 * Copyright (C) 2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.scaladsl

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

import akka.Done
import akka.NotUsed
import akka.actor.ActorSystem
import akka.grpc.GrpcClientSettings
import akka.http.scaladsl.Http
import akka.stream.StreamDetachedException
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
    extends TestKit(
      ActorSystem(
        s"ConcurrentCallsBurstSpec-$backend",
        ConfigFactory
          .parseString(s"""akka.grpc.client."*".backend = "$backend"
                         akka.http.server.http2.max-concurrent-streams = 256""")
          .withFallback(ConfigFactory.load())))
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
  private def withBurst(
      test: (GreeterServiceClient, Seq[Future[HelloReply]]) => Unit,
      whileUnanswered: GreeterServiceClient => Unit = _ => ()): Unit = {
    val unanswered = new AtomicInteger
    val release = Promise[Done]()
    val service = new CountingGreeterServiceImpl {
      override def sayHello(in: HelloRequest): Future[HelloReply] =
        if (in.name == "burst") {
          unanswered.incrementAndGet()
          release.future.flatMap(_ => super.sayHello(in))
        } else super.sayHello(in)
    }
    val binding = Http().newServerAt("127.0.0.1", 0).bind(GreeterServiceHandler(service)).futureValue
    val client = GreeterServiceClient(
      GrpcClientSettings.connectToServiceAt("127.0.0.1", binding.localAddress.getPort).withTls(false))
    try {
      // once this is answered the client knows how many concurrent streams the server allows
      client.sayHello(HelloRequest("first")).futureValue

      // with all of the server's streams in use first, the client can only queue the rest
      val inProgress = Vector.fill(256)(client.sayHello(HelloRequest("burst")))
      eventually(unanswered.get shouldBe 256)
      val calls = inProgress ++ Vector.fill(numberOfCalls - 256)(client.sayHello(HelloRequest("burst")))
      // the akka-http backend rejects asynchronously, wait until it has dealt with about all the calls
      if (backend == "akka-http") eventually(calls.count(_.isCompleted) should be >= numberOfCalls - 4600)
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
        // the queue, the server's streams and a few calls in between
        (calls.size - failures.size) should (be >= 4242 + 256 and be <= 4600)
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
            // the responses are never run, so nothing but the rejection can stop the request stream
            client.streamHellos(requests)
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
      statusCode(failure) shouldBe Status.Code.UNAVAILABLE
      if (backend == "akka-http")
        failure.asInstanceOf[StatusRuntimeException].getStatus.getCause shouldBe a[StreamDetachedException]
      client.close().futureValue
    }

    if (backend == "akka-http") {
      "fail new calls while earlier calls still wait to be sent" in {
        // nothing listens on the port, so the first calls stay queued and the client does not finish closing
        val client = GreeterServiceClient(GrpcClientSettings.connectToServiceAt("127.0.0.1", 1).withTls(false))
        Vector.fill(10)(client.sayHello(HelloRequest("waiting")))
        client.close()
        statusCode(client.sayHello(HelloRequest("late")).failed.futureValue) shouldBe Status.Code.UNAVAILABLE
      }
    }
  }
}

class ConcurrentCallerThreadsSpec
    extends TestKit(
      ActorSystem(
        "ConcurrentCallerThreadsSpec",
        ConfigFactory
          .parseString("""akka.grpc.client."*".backend = "akka-http"
                          akka.http.server.http2.max-concurrent-streams = 100000""")
          .withFallback(ConfigFactory.load())))
    with AnyWordSpecLike
    with Matchers
    with ScalaFutures
    with BeforeAndAfterAll {

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(30.seconds, Span(50, Millis))
  import system.dispatcher

  override protected def afterAll(): Unit = TestKit.shutdownActorSystem(system)

  "Calls from many threads - akka-http" should {
    "not be rejected while the server has free streams" in {
      val binding =
        Http().newServerAt("127.0.0.1", 0).bind(GreeterServiceHandler(new CountingGreeterServiceImpl)).futureValue
      val client = GreeterServiceClient(
        GrpcClientSettings.connectToServiceAt("127.0.0.1", binding.localAddress.getPort).withTls(false))
      try {
        client.sayHello(HelloRequest("first")).futureValue

        val calls = new ConcurrentLinkedQueue[Future[HelloReply]]
        val start = new CountDownLatch(1)
        val threads = Vector.fill(16)(new Thread(() => {
          start.await()
          (1 to 2000).foreach(_ => calls.add(client.sayHello(HelloRequest("burst"))))
        }))
        threads.foreach(_.start())
        start.countDown()
        threads.foreach(_.join())

        Future.sequence(calls.asScala.toVector).futureValue.size shouldBe 32000
      } finally {
        client.close()
        binding.terminate(1.second).futureValue
      }
    }
  }
}
