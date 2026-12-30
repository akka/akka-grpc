/*
 * Copyright (C) 2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.scaladsl

import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.{ CountDownLatch, Executor, LinkedBlockingQueue, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }
import javax.net.ssl.{ KeyManagerFactory, SSLContext }

import scala.concurrent.{ Future, Promise }
import scala.concurrent.duration._

import akka.Done
import akka.actor.ActorSystem
import akka.event.Logging
import akka.grpc.GrpcClientSettings
import akka.grpc.SSLContextUtils
import akka.http.scaladsl.{ ConnectionContext, Http }
import akka.http.scaladsl.model.HttpRequest
import akka.pki.pem.{ DERPrivateKeyLoader, PEMDecoder }
import akka.stream.KillSwitches
import akka.stream.scaladsl.{ Keep, Sink, Source, Tcp }
import akka.testkit.{ TestKit, TestProbe }
import akka.util.ByteString
import com.typesafe.config.ConfigFactory
import example.myapp.helloworld.grpc.helloworld._
import io.grpc.{ CallCredentials, Metadata, SecurityLevel, Status, StatusRuntimeException }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Span
import org.scalatest.wordspec.AnyWordSpec

class CallCredentialsSpec extends AnyWordSpec with Matchers with BeforeAndAfterAll with ScalaFutures {
  implicit val system: ActorSystem = ActorSystem("CallCredentialsSpec", ConfigFactory.load())

  override implicit val patienceConfig: PatienceConfig = PatienceConfig(10.seconds, Span(10, org.scalatest.time.Millis))

  private val received = new LinkedBlockingQueue[HttpRequest]

  private val binding = {
    val handler = GreeterServiceHandler(new CountingGreeterServiceImpl() {
      override def itKeepsTalking(in: Source[HelloRequest, akka.NotUsed]) =
        in.runWith(Sink.head).map(r => HelloReply(r.name))(system.dispatcher)
    })
    Http()
      .newServerAt("127.0.0.1", 0)
      .bind { request =>
        received.add(request)
        handler(request)
      }
      .futureValue
  }

  private val tlsBinding = {
    def resource(name: String) = getClass.getResourceAsStream(name)
    val key = DERPrivateKeyLoader.load(
      PEMDecoder.decode(scala.io.Source.fromInputStream(resource("/certs/server1.key")).mkString))
    val certificate = CertificateFactory.getInstance("X.509").generateCertificate(resource("/certs/server1.pem"))
    val keyStore = KeyStore.getInstance("PKCS12")
    keyStore.load(null)
    keyStore.setKeyEntry("private", key, Array.empty[Char], Array(certificate))
    val keyManagerFactory = KeyManagerFactory.getInstance("SunX509")
    keyManagerFactory.init(keyStore, Array.empty[Char])
    val sslContext = SSLContext.getInstance("TLS")
    sslContext.init(keyManagerFactory.getKeyManagers, null, null)
    Http()
      .newServerAt("127.0.0.1", 0)
      .enableHttps(ConnectionContext.httpsServer(sslContext))
      .bind(GreeterServiceHandler(new CountingGreeterServiceImpl()))
      .futureValue
  }

  private val textKey = Metadata.Key.of("x-token", Metadata.ASCII_STRING_MARSHALLER)
  private val binaryKey = Metadata.Key.of("x-token-bin", Metadata.BINARY_BYTE_MARSHALLER)

  private def token(value: String): Metadata = {
    val metadata = new Metadata()
    metadata.put(textKey, value)
    metadata.put(binaryKey, value.getBytes("UTF-8"))
    metadata
  }

  private def credentials(
      f: (CallCredentials.RequestInfo, Executor, CallCredentials.MetadataApplier) => Unit): CallCredentials =
    new CallCredentials {
      override def applyRequestMetadata(
          requestInfo: CallCredentials.RequestInfo,
          appExecutor: Executor,
          applier: CallCredentials.MetadataApplier): Unit = f(requestInfo, appExecutor, applier)
    }

  private val syncToken = credentials((_, _, applier) => applier.apply(token("secret")))

  // forwards to the server, the future completes when the first connection through it is closed
  private def proxy(): (Int, Future[Done]) = {
    val disconnected = Promise[Done]()
    val proxyBinding = Tcp(system)
      .bind("127.0.0.1", 0)
      .to(Sink.foreach { connection =>
        val toServer =
          Tcp(system).outgoingConnection("127.0.0.1", binding.localAddress.getPort).watchTermination() { (_, done) =>
            disconnected.completeWith(done)
          }
        connection.handleWith(toServer)
        ()
      })
      .run()
      .futureValue
    (proxyBinding.localAddress.getPort, disconnected.future)
  }

  private def client(backend: String, callCredentials: CallCredentials, port: Int = binding.localAddress.getPort) =
    GreeterServiceClient(
      GrpcClientSettings
        .connectToServiceAt("127.0.0.1", port)
        .withTls(false)
        .withBackend(backend)
        .withCallCredentials(callCredentials))

  private def lateAfterFirstCall(release: Promise[Unit], asked: Promise[Unit] = Promise[Unit]()): CallCredentials = {
    val first = new AtomicBoolean(true)
    credentials { (_, _, applier) =>
      if (first.getAndSet(false)) applier.apply(token("first"))
      else {
        asked.trySuccess(())
        release.future.foreach(_ => applier.apply(token("late")))(system.dispatcher)
      }
    }
  }

  // the akka-http client does not complete calls that are in flight when closed before it has connected
  private def connectedClient(
      backend: String,
      callCredentials: CallCredentials,
      port: Int = binding.localAddress.getPort) = {
    val c = client(backend, callCredentials, port)
    c.sayHello(HelloRequest("connect")).futureValue
    c
  }

  private def nextRequest(): HttpRequest = {
    val request = received.poll(10, TimeUnit.SECONDS)
    request should not be null
    request
  }

  private def header(request: HttpRequest, name: String): Option[String] =
    request.headers.find(_.is(name)).map(_.value)

  private def expectToken(request: HttpRequest, value: String) = {
    header(request, "x-token") shouldBe Some(value)
    header(request, "x-token-bin").map(v => ByteString(v).decodeBase64.utf8String) shouldBe Some(value)
  }

  private def status(t: Throwable): Status = t match {
    case e: StatusRuntimeException =>
      e.getTrailers should not be null
      e.getStatus
    case other => fail(s"unexpected $other")
  }

  for (backend <- Seq("netty", "akka-http")) {
    s"Call credentials with the $backend client" should {
      "add their metadata to unary and streaming calls" in {
        received.clear()
        val c = client(backend, syncToken)

        c.sayHello(HelloRequest("a")).futureValue
        expectToken(nextRequest(), "secret")

        c.sayHello().addHeader("x-other", "other").invoke(HelloRequest("a")).futureValue
        val request = nextRequest()
        expectToken(request, "secret")
        header(request, "x-other") shouldBe Some("other")

        c.itKeepsReplying(HelloRequest("a")).runWith(Sink.seq).futureValue
        expectToken(nextRequest(), "secret")

        c.itKeepsTalking(Source.single(HelloRequest("a"))).futureValue
        expectToken(nextRequest(), "secret")

        c.streamHellos(Source.single(HelloRequest("a"))).runWith(Sink.seq).futureValue
        expectToken(nextRequest(), "secret")
        c.close()
      }

      "wait for metadata that is applied later, from the app executor" in {
        received.clear()
        val release = Promise[Unit]()
        val c = client(
          backend,
          credentials((_, executor, applier) =>
            release.future
              .foreach(_ => applier.apply(token("later")))(scala.concurrent.ExecutionContext.fromExecutor(executor))))

        val reply = c.sayHello(HelloRequest("a"))
        received.poll(300, TimeUnit.MILLISECONDS) shouldBe null
        release.success(())
        reply.futureValue
        expectToken(nextRequest(), "later")
        c.close()
      }

      "be applied for each call" in {
        received.clear()
        val calls = new AtomicInteger
        val c = client(
          backend,
          credentials { (_, _, applier) =>
            applier.apply(token(s"token-${calls.incrementAndGet()}"))
          })

        c.sayHello(HelloRequest("a")).futureValue
        expectToken(nextRequest(), "token-1")
        c.sayHello(HelloRequest("a")).futureValue
        expectToken(nextRequest(), "token-2")
        c.close()
      }

      "describe the call in the request info" in {
        val info = Promise[(String, String, SecurityLevel, Boolean)]()
        val c = client(
          backend,
          credentials { (requestInfo, _, applier) =>
            info.trySuccess(
              (
                requestInfo.getAuthority,
                requestInfo.getMethodDescriptor.getFullMethodName,
                requestInfo.getSecurityLevel,
                requestInfo.getCallOptions.getCredentials != null))
            applier.apply(new Metadata())
          })

        c.sayHello(HelloRequest("a")).futureValue
        val (authority, method, securityLevel, hasCredentials) = info.future.futureValue
        authority shouldBe "127.0.0.1"
        method shouldBe "helloworld.GreeterService/SayHello"
        securityLevel shouldBe SecurityLevel.NONE
        hasCredentials shouldBe true
        c.close()
      }

      "fail the call with the status given to fail" in {
        received.clear()
        val c = client(
          backend,
          credentials((_, _, applier) => applier.fail(Status.UNAUTHENTICATED.withDescription("no token"))))

        val unary = status(c.sayHello(HelloRequest("a")).failed.futureValue)
        unary.getCode shouldBe Status.Code.UNAUTHENTICATED
        unary.getDescription shouldBe "no token"

        val streaming = status(c.itKeepsReplying(HelloRequest("a")).runWith(Sink.seq).failed.futureValue)
        streaming.getCode shouldBe Status.Code.UNAUTHENTICATED
        received shouldBe empty
        c.close()
      }

      "fail with INTERNAL for a status that only a server may send" in {
        val cause = new RuntimeException("cause")
        val c = client(backend, credentials((_, _, applier) => applier.fail(Status.NOT_FOUND.withCause(cause))))
        val failure = status(c.sayHello(HelloRequest("a")).failed.futureValue)
        failure.getCode shouldBe Status.Code.INTERNAL
        failure.getCause shouldBe cause
        c.close()
      }

      "replace every status code that only a server may send" in {
        import Status.Code._
        val serverOnly =
          Set(INVALID_ARGUMENT, NOT_FOUND, ALREADY_EXISTS, FAILED_PRECONDITION, ABORTED, OUT_OF_RANGE, DATA_LOSS)
        Status.Code.values().filterNot(_ == OK).foreach { code =>
          val c = client(backend, credentials((_, _, applier) => applier.fail(code.toStatus)))
          val expected = if (serverOnly(code)) INTERNAL else code
          status(c.sayHello(HelloRequest("a")).failed.futureValue).getCode shouldBe expected
          c.close()
        }
      }

      "reject fail with an OK status" in {
        val rejected = Promise[Throwable]()
        val c = client(
          backend,
          credentials { (_, _, applier) =>
            try applier.fail(Status.OK)
            catch { case e: IllegalArgumentException => rejected.success(e) }
            applier.apply(token("secret"))
          })
        c.sayHello(HelloRequest("a")).futureValue
        rejected.future.futureValue
        c.close()
      }

      "reject a second fail" in {
        val second = Promise[Throwable]()
        val c = client(
          backend,
          credentials { (_, _, applier) =>
            applier.fail(Status.UNAUTHENTICATED)
            try applier.fail(Status.UNAVAILABLE)
            catch { case e: IllegalStateException => second.success(e) }
          })
        status(c.sayHello(HelloRequest("a")).failed.futureValue).getCode shouldBe Status.Code.UNAUTHENTICATED
        second.future.futureValue
        c.close()
      }

      "fail the call when they throw an Error" in {
        val c = client(backend, credentials((_, _, _) => throw new NoClassDefFoundError("missing")))
        status(c.sayHello(HelloRequest("a")).failed.futureValue).getCode shouldBe Status.Code.UNAUTHENTICATED
        c.close().futureValue
      }

      "not run blocking work on the default dispatcher" in {
        val thread = Promise[String]()
        val c = client(
          backend,
          credentials { (_, executor, applier) =>
            executor.execute { () =>
              thread.success(Thread.currentThread().getName)
              applier.apply(token("secret"))
            }
          })
        c.sayHello(HelloRequest("a")).futureValue
        (thread.future.futureValue should not).include("akka.actor.default-dispatcher")
        c.close()
      }

      "fail the call with UNAUTHENTICATED when they throw" in {
        val boom = new RuntimeException("boom")
        val c = client(backend, credentials((_, _, _) => throw boom))
        val failure = status(c.sayHello(HelloRequest("a")).failed.futureValue)
        failure.getCode shouldBe Status.Code.UNAUTHENTICATED
        failure.getCause shouldBe boom
        c.close()
      }

      "cancel the request stream of a failed call" in {
        val c = client(backend, credentials((_, _, applier) => applier.fail(Status.UNAUTHENTICATED)))
        val cancelled = Promise[Unit]()
        val requests = Source
          .maybe[HelloRequest]
          .watchTermination() { (mat, done) =>
            done.onComplete(_ => cancelled.trySuccess(()))(system.dispatcher)
            mat
          }
          .mapMaterializedValue(_ => akka.NotUsed)
        status(c.itKeepsTalking(requests).failed.futureValue).getCode shouldBe Status.Code.UNAUTHENTICATED
        cancelled.future.futureValue
        c.close()
      }

      "reject a second apply" in {
        val second = Promise[Throwable]()
        val c = client(
          backend,
          credentials { (_, _, applier) =>
            applier.apply(token("first"))
            try applier.apply(token("second"))
            catch { case e: Throwable => second.success(e) }
          })
        c.sayHello(HelloRequest("a")).futureValue
        second.future.futureValue shouldBe an[IllegalStateException]
        c.close()
      }

      "send a call made just before the client is closed" in {
        val c = connectedClient(backend, syncToken)
        val reply = c.sayHello(HelloRequest("a"))
        c.close()
        reply.futureValue
      }

      "complete a call whose metadata arrives after the client is closed" in {
        val release = Promise[Unit]()
        val c = connectedClient(backend, lateAfterFirstCall(release))
        val reply = c.sayHello(HelloRequest("a"))
        c.close()
        release.success(())
        reply.futureValue
        c.closed.futureValue
      }

      "close although the credentials never answer" in {
        val c = connectedClient(backend, lateAfterFirstCall(Promise[Unit]()))
        val reply = c.sayHello(HelloRequest("a"))
        c.close().futureValue
        c.close().futureValue
        reply.isCompleted shouldBe false
      }

      "close the connection once a late call has completed" in {
        val release = Promise[Unit]()
        val (port, disconnected) = proxy()
        val c = connectedClient(backend, lateAfterFirstCall(release), port)
        val reply = c.sayHello(HelloRequest("a"))
        c.close()
        c.close()
        release.success(())
        reply.futureValue
        disconnected.futureValue
      }

      "complete a call when the client is closed while the credentials are being applied" in {
        val applying = Promise[Unit]()
        val closed = new CountDownLatch(1)
        val first = new AtomicBoolean(true)
        val c = connectedClient(
          backend,
          credentials { (_, _, applier) =>
            if (!first.getAndSet(false)) {
              applying.success(())
              closed.await(10, TimeUnit.SECONDS)
            }
            applier.apply(token("slow"))
          })
        val reply = Future(c.sayHello(HelloRequest("a")))(system.dispatcher).flatMap(identity)(system.dispatcher)
        applying.future.futureValue
        c.close()
        closed.countDown()
        reply.futureValue
      }

      "close when the credentials never answer a call that was being applied" in {
        val applying = Promise[Unit]()
        val closeCalled = new CountDownLatch(1)
        val first = new AtomicBoolean(true)
        val c = connectedClient(
          backend,
          credentials { (_, _, applier) =>
            if (first.getAndSet(false)) applier.apply(token("first"))
            else {
              applying.success(())
              closeCalled.await(10, TimeUnit.SECONDS)
            }
          })
        Future(c.sayHello(HelloRequest("a")))(system.dispatcher)
        applying.future.futureValue
        val closed = c.close()
        closeCalled.countDown()
        closed.futureValue
      }

      "reject a call made after the client is closed" in {
        val release = Promise[Unit]()
        val c = connectedClient(backend, lateAfterFirstCall(release))
        val pending = c.sayHello(HelloRequest("a"))
        c.close()
        // no trailers check, Netty has none here
        val rejected = c.sayHello(HelloRequest("b")).failed.futureValue
        rejected.asInstanceOf[StatusRuntimeException].getStatus.getCode shouldBe Status.Code.UNAVAILABLE
        release.success(())
        pending.futureValue
      }
    }
  }

  "Call credentials over TLS" should {
    for (backend <- Seq("netty", "akka-http")) {
      s"see a secure transport and the overridden authority with the $backend client" in {
        val info = Promise[(String, SecurityLevel)]()
        val c = GreeterServiceClient(
          GrpcClientSettings
            .connectToServiceAt("127.0.0.1", tlsBinding.localAddress.getPort)
            .withTrustManager(SSLContextUtils.trustManagerFromResource("/certs/ca.pem"))
            .withOverrideAuthority("foo.test.google.fr")
            .withBackend(backend)
            .withCallCredentials(credentials { (requestInfo, _, applier) =>
              info.trySuccess((requestInfo.getAuthority, requestInfo.getSecurityLevel))
              applier.apply(token("secret"))
            }))

        c.sayHello(HelloRequest("a")).futureValue
        val (authority, securityLevel) = info.future.futureValue
        authority shouldBe "foo.test.google.fr"
        securityLevel shouldBe SecurityLevel.PRIVACY_AND_INTEGRITY
        c.close()
      }
    }
  }

  "Closing the akka-http client" should {
    "wait for ongoing calls when no call waits for its credentials" in {
      val c = client("akka-http", syncToken)
      val moreRequests = Promise[Option[HelloRequest]]()
      val firstReply = Promise[HelloReply]()
      val done = c
        .streamHellos(Source.single(HelloRequest("a")).concat(Source.future(moreRequests.future).mapConcat(_.toList)))
        .runWith(Sink.foreach(firstReply.trySuccess(_)))
      firstReply.future.futureValue

      val closed = c.close()
      Thread.sleep(300)
      closed.isCompleted shouldBe false

      moreRequests.success(None)
      done.futureValue
      closed.futureValue
    }
  }

  // a stream that stays open until the returned promise is completed
  private def openStream(c: GreeterServiceClient): (Promise[Option[HelloRequest]], Future[Done]) = {
    val moreRequests = Promise[Option[HelloRequest]]()
    val firstReply = Promise[HelloReply]()
    val done = c
      .streamHellos(Source.single(HelloRequest("a")).concat(Source.future(moreRequests.future).mapConcat(_.toList)))
      .runWith(Sink.foreach(firstReply.trySuccess(_)))
    firstReply.future.futureValue
    (moreRequests, done)
  }

  private def expectCloseToWaitFor(closed: Future[Done], stream: (Promise[Option[HelloRequest]], Future[Done])) = {
    val (moreRequests, done) = stream
    Thread.sleep(300)
    closed.isCompleted shouldBe false
    moreRequests.success(None)
    done.futureValue
    closed.futureValue
  }

  "Closing the akka-http client with call credentials" should {
    // only akka-http: Netty is not consistent about this once it has asked for the credentials
    "not send a call that is cancelled while waiting for the credentials" in {
      val release = Promise[Unit]()
      val asked = Promise[Unit]()
      val c = connectedClient("akka-http", lateAfterFirstCall(release, asked))
      received.clear()

      val requestsCancelled = Promise[Done]()
      val requests = Source.single(HelloRequest("a")).watchTermination() { (_, done) =>
        requestsCancelled.completeWith(done)
        akka.NotUsed
      }
      val killSwitch = c.streamHellos(requests).viaMat(KillSwitches.single)(Keep.right).to(Sink.ignore).run()
      asked.future.futureValue
      killSwitch.shutdown()
      requestsCancelled.future.futureValue
      release.success(())

      received.poll(500, TimeUnit.MILLISECONDS) shouldBe null
      c.close()
    }

    // Netty keeps the connection until the credentials answer, also after the call is cancelled
    "close the connection when the call waiting for credentials is cancelled" in {
      val (port, disconnected) = proxy()
      val asked = Promise[Unit]()
      val c = connectedClient("akka-http", lateAfterFirstCall(Promise[Unit](), asked), port)
      val killSwitch =
        c.streamHellos(Source.single(HelloRequest("a"))).viaMat(KillSwitches.single)(Keep.right).to(Sink.ignore).run()
      asked.future.futureValue
      killSwitch.shutdown()
      c.close()
      disconnected.futureValue
    }

    "report a full queue, not a closed client, when a late call does not fit" in {
      val release = Promise[Unit]()
      val first = new AtomicBoolean(true)
      // only the first call waits, so only that one keeps the queue open
      val lateFirst = credentials { (_, _, applier) =>
        if (first.getAndSet(false)) release.future.foreach(_ => applier.apply(token("late")))(system.dispatcher)
        else applier.apply(token("secret"))
      }
      // nothing listens on the port, so calls stay queued
      val c = client("akka-http", lateFirst, port = 1)
      val late = c.sayHello(HelloRequest("late"))
      // more than the queue holds
      Vector.fill(5000)(c.sayHello(HelloRequest("waiting")))
      c.close()
      release.success(())
      late.failed.futureValue
        .asInstanceOf[StatusRuntimeException]
        .getStatus
        .getCode shouldBe Status.Code.RESOURCE_EXHAUSTED
    }

    "wait for ongoing calls when closed while a late call is being sent" in {
      val block = new AtomicBoolean(false)
      val waiting = Promise[CallCredentials.MetadataApplier]()
      val c = client(
        "akka-http",
        credentials { (_, _, applier) =>
          if (block.get) waiting.success(applier) else applier.apply(token("secret"))
        })
      val stream = openStream(c)
      block.set(true)
      val sending = Promise[Unit]()
      val closeCalled = new CountDownLatch(1)
      // a failed call runs its request stream while it is being sent
      c.itKeepsTalking(Source.single(HelloRequest("b")).mapMaterializedValue { notUsed =>
        sending.success(())
        closeCalled.await(10, TimeUnit.SECONDS)
        notUsed
      })
      val applier = waiting.future.futureValue
      Future(applier.fail(Status.UNAUTHENTICATED))(system.dispatcher)
      sending.future.futureValue
      val closed = c.close()
      closeCalled.countDown()
      expectCloseToWaitFor(closed, stream)
    }

    "wait for ongoing calls after a late answer" in {
      val release = Promise[Unit]()
      val c = connectedClient("akka-http", lateAfterFirstCall(release))
      val late = c.sayHello(HelloRequest("a"))
      release.success(())
      late.futureValue
      val stream = openStream(c)
      expectCloseToWaitFor(c.close(), stream)
    }

    "wait for ongoing calls when closed while an answered call is still being applied" in {
      val applying = Promise[Unit]()
      val closeCalled = new CountDownLatch(1)
      val block = new AtomicBoolean(false)
      val c = client(
        "akka-http",
        credentials { (_, _, applier) =>
          applier.apply(token("secret"))
          if (block.get) {
            applying.success(())
            closeCalled.await(10, TimeUnit.SECONDS)
          }
        })
      val stream = openStream(c)
      block.set(true)
      val reply = Future(c.sayHello(HelloRequest("a")))(system.dispatcher).flatMap(identity)(system.dispatcher)
      applying.future.futureValue
      val closed = c.close()
      closeCalled.countDown()
      reply.futureValue
      expectCloseToWaitFor(closed, stream)
    }
  }

  "Call credentials that throw with the akka-http client" should {
    "keep the interrupt flag of the thread" in {
      val c = client("akka-http", credentials((_, _, _) => throw new InterruptedException("stop")))
      val reply = c.sayHello(HelloRequest("a"))
      Thread.interrupted() shouldBe true
      status(reply.failed.futureValue).getCode shouldBe Status.Code.UNAUTHENTICATED
      c.close()
    }

    "only log a warning when they have already applied their metadata" in {
      val warnings = TestProbe()
      system.eventStream.subscribe(warnings.ref, classOf[Logging.Warning])
      val c = client(
        "akka-http",
        credentials { (_, _, applier) =>
          applier.apply(token("secret"))
          throw new IllegalStateException("after apply")
        })

      c.sayHello(HelloRequest("a")).futureValue
      warnings.fishForSpecificMessage() {
        case w: Logging.Warning if w.message == "Call credentials threw after calling apply() or fail()" => w
      }
      system.eventStream.unsubscribe(warnings.ref)
      c.close()
    }
  }

  "Call credentials metadata" should {
    for (backend <- Seq("netty", "akka-http")) {
      s"follow request metadata with the same key with the $backend client" in {
        received.clear()
        val c = client(backend, syncToken)
        c.sayHello().addHeader("x-token", "from-request").invoke(HelloRequest("a")).futureValue
        nextRequest().headers.filter(_.is("x-token")).map(_.value) shouldBe Seq("from-request", "secret")
        c.close()
      }
    }
  }

  override def afterAll(): Unit = {
    binding.unbind().futureValue
    tlsBinding.unbind().futureValue
    TestKit.shutdownActorSystem(system)
    super.afterAll()
  }
}
