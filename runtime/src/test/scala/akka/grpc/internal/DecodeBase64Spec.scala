/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import akka.actor.ActorSystem
import akka.stream.scaladsl.{ Sink, Source }
import akka.stream.testkit.scaladsl.TestSink
import akka.testkit.TestKit
import akka.util.ByteString
import scala.concurrent.duration._

import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class DecodeBase64Spec
    extends TestKit(ActorSystem("DecodeBase64Spec"))
    with AnyWordSpecLike
    with Matchers
    with ScalaFutures
    with BeforeAndAfterAll {

  private implicit val ec: scala.concurrent.ExecutionContext = system.dispatcher
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(5.seconds, 10.millis)

  private val data = ByteString(Range(-128, 128).map(_.toByte).toArray)

  "DecodeBase64" should {
    "handle a single element" in {
      Source
        .single(data.encodeBase64)
        .via(DecodeBase64())
        .runWith(TestSink[ByteString]())
        .request(1)
        .expectNext(data)
        .expectComplete()
    }

    "handle a chunked stream" in {
      val encodedData = data.encodeBase64
      for (i <- Range(1, 12)) {
        val chunks = encodedData.grouped(i).toList
        Source(chunks)
          .via(DecodeBase64())
          .fold(ByteString.empty)(_.concat(_))
          .runWith(TestSink[ByteString]())
          .request(1)
          .expectNext(data)
          .expectComplete()
      }
    }

    "handle a chunked stream with mid-stream flushes" in {
      for (i <- Range(1, 9)) {
        val chunks = data.grouped(i).toList
        Source(chunks.map(_.encodeBase64))
          .via(DecodeBase64())
          .runWith(TestSink[ByteString]())
          .request(chunks.length)
          .expectNextN(chunks)
          .expectComplete()
      }
    }
  }

  "DecodeBase64 with individually padded segments" should {
    val segments = List(ByteString("a"), ByteString("ab"), ByteString("abc"), ByteString("abcd"))

    "decode segments delivered in a single chunk" in {
      Source
        .single(segments.map(_.encodeBase64).reduce(_ ++ _))
        .via(DecodeBase64())
        .fold(ByteString.empty)(_.concat(_))
        .runWith(TestSink[ByteString]())
        .request(1)
        .expectNext(segments.reduce(_ ++ _))
        .expectComplete()
    }

    "decode segments delivered in small chunks" in {
      val encoded = segments.map(_.encodeBase64).reduce(_ ++ _)
      for (i <- Range(1, 12)) {
        Source(encoded.grouped(i).toList)
          .via(DecodeBase64())
          .fold(ByteString.empty)(_.concat(_))
          .runWith(TestSink[ByteString]())
          .request(1)
          .expectNext(segments.reduce(_ ++ _))
          .expectComplete()
      }
    }
  }

  "DecodeBase64.decodeLenient" should {
    "accept padded, unpadded and partially padded input" in {
      for (encoded <- Seq("YWJjZA==", "YWJjZA", "YWJjZA=", "YWI=", "YWI")) {
        assert(
          DecodeBase64.decodeLenient(ByteString(encoded)).utf8String == "abcd".take(
            if (encoded.startsWith("YWI")) 2 else 4))
      }
    }

    "accept empty input" in {
      assert(DecodeBase64.decodeLenient(ByteString.empty).isEmpty)
    }

    "reject characters outside the base64 alphabet" in {
      assertThrows[IllegalArgumentException](DecodeBase64.decodeLenient(ByteString("YW!j")))
    }

    "reject padding anywhere but at the end of the value" in {
      for (encoded <- Seq("QUJ=RA==", "QQ==Qg==", "QUJD=RA==", "QQ=QQ=QUJD", "=QUJD", "QUJD=")) {
        withClue(encoded) { assertThrows[IllegalArgumentException](DecodeBase64.decodeLenient(ByteString(encoded))) }
      }
    }

    "reject padding that does not follow a partial group" in {
      for (encoded <- Seq("=", "====", "QQ=====", "QQQ==", "Q=", "Q==")) {
        withClue(encoded) { assertThrows[IllegalArgumentException](DecodeBase64.decodeLenient(ByteString(encoded))) }
      }
    }
  }

  "DecodeBase64.decodeSegments" should {
    "accept individually padded segments, then an unpadded or partially padded one" in {
      assert(DecodeBase64.decodeSegments(ByteString("YQ==YWI=YWJjYWJjZA==")).utf8String == "aababcabcd")
      assert(DecodeBase64.decodeSegments(ByteString("YQ==YWI")).utf8String == "aab")
      assert(DecodeBase64.decodeSegments(ByteString("YQ==YWI=")).utf8String == "aab")
      assert(DecodeBase64.decodeSegments(ByteString("QUJ=RA==QUJD")).utf8String == "ABDABC")
    }

    "find padding in any buffer of a ByteString made of several" in {
      val parts = Seq("YWJj", "YQ", "==YWI=", "", "YWJjYWJjZA==", "YWJj")
      val rope = parts.map(ByteString(_)).foldLeft(ByteString.empty)(_ ++ _)
      assert(DecodeBase64.decodeSegments(rope) == DecodeBase64.decodeSegments(ByteString(parts.mkString)))
      assert(DecodeBase64.decodeSegments(rope).utf8String == "abcaababcabcdabc")
      assert(DecodeBase64.decodeLenient(ByteString("YWJj") ++ ByteString("ZA==")).utf8String == "abcd")
    }

    "decode many padded segments in a ByteString of many buffers in linear time" in {
      // A client can send small DATA frames that arrive as one element with a buffer per frame
      val segments = 65536
      val rope = (1 to segments).foldLeft(ByteString.empty)((acc, _) => acc ++ ByteString("QQ=="))
      val start = System.nanoTime()
      val decoded = DecodeBase64.decodeSegments(rope)
      val tookMillis = (System.nanoTime() - start) / 1000000
      decoded shouldBe ByteString("A" * segments)
      // quadratic behavior takes several seconds here (7 s measured), linear takes a few milliseconds
      tookMillis should be < 1000L
    }

    "decode a slice of a larger array" in {
      val input = ByteString("xxYQ==YQ==yy").slice(2, 10)
      DecodeBase64.decodeSegments(input) shouldBe ByteString("aa")
    }

    "give the same result as decoding one segment at a time, for every short input" in {
      def reference(bytes: ByteString): Either[Class[_], ByteString] =
        try {
          val result = ByteString.newBuilder
          var rest = bytes
          while (rest.nonEmpty) {
            val pad = rest.indexOf('='.toByte)
            if (pad < 0) {
              result ++= rest.decodeBase64
              rest = ByteString.empty
            } else {
              val end = pad + rest.drop(pad).takeWhile(_ == '='.toByte).length
              val run = end - pad
              if (!(pad % 4 >= 2 && run <= 4 - pad % 4) || (end < rest.length && end % 4 != 0))
                throw new IllegalArgumentException("Invalid base64 padding")
              result ++= rest.take(pad).decodeBase64
              rest = rest.drop(end)
            }
          }
          Right(result.result())
        } catch { case e: IllegalArgumentException => Left(e.getClass) }
      def actual(bytes: ByteString): Either[Class[_], ByteString] =
        try Right(DecodeBase64.decodeSegments(bytes))
        catch { case e: IllegalArgumentException => Left(e.getClass) }

      val alphabet = "AQ=!"
      for (length <- 0 to 8; n <- 0 until math.pow(alphabet.length, length).toInt) {
        val input = ByteString(
          Seq.tabulate(length)(i => alphabet((n / math.pow(alphabet.length, i).toInt) % alphabet.length)).mkString)
        withClue(input.utf8String + ": ") { actual(input) shouldBe reference(input) }
      }
    }

    "reject padding that does not end a group of four" in {
      for (encoded <- Seq("QQ=QQ=QUJD", "QQ=QUJD", "=", "====", "QQ===QUJD", "QQQ==")) {
        withClue(encoded) { assertThrows[IllegalArgumentException](DecodeBase64.decodeSegments(ByteString(encoded))) }
      }
    }

    "give the same result for any chunking as for the whole body" in {
      val inputs = Seq(
        "YQ==YWI=YWJjYWJjZA==",
        "YQ==YWI",
        "YQ==YWI=",
        "YWJjZA",
        "YWJjZA=",
        "QQ=QQ=QUJD",
        "QQ=QUJD",
        "QUJ=RA==QUJD",
        "QQ===QUJD",
        "QQQ==",
        "====",
        "QUJDQQ=",
        "QUJDQQ==QUJD",
        "!!!!",
        "QUJD!!!!")
      def whole(input: String): Either[Throwable, ByteString] =
        try Right(DecodeBase64.decodeSegments(ByteString(input)))
        catch { case e: IllegalArgumentException => Left(e) }
      def streamed(chunks: List[ByteString]): Either[Throwable, ByteString] =
        Source(chunks)
          .via(DecodeBase64())
          .fold(ByteString.empty)(_.concat(_))
          .runWith(Sink.head)
          .transform(scala.util.Success(_))
          .futureValue
          .toEither
      for (input <- inputs; size <- 1 to input.length) {
        val streamedResult = streamed(ByteString(input).grouped(size).toList)
        withClue(s"$input in chunks of $size: ") {
          (whole(input), streamedResult) match {
            case (Right(expected), Right(actual)) => actual shouldBe expected
            case (Left(_), Left(_))               => succeed
            case (w, s)                           => fail(s"whole: $w, streamed: $s")
          }
        }
      }
    }

    "be used by the strict grpc-web-text decoder" in {
      val frame =
        GrpcProtocolWebText.newWriter(Identity).encodeFrame(akka.grpc.GrpcProtocol.DataFrame(data)).data.decodeBase64
      val reader = GrpcProtocolWebText.newReader(Identity)
      // the frame header and the body as two individually padded segments
      val (header, body) = frame.splitAt(5)
      val twoSegments = header.encodeBase64 ++ body.encodeBase64
      val decoded = reader.decodeSingleFrame(twoSegments)
      assert(decoded == data)
    }
  }

  override protected def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
  }
}
