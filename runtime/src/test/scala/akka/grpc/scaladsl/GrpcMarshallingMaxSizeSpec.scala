/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.scaladsl

import akka.actor.ActorSystem
import akka.grpc.internal.AbstractGrpcProtocol
import akka.http.scaladsl.model.{ ContentType, HttpEntity, HttpMethods, HttpRequest, MediaType }
import akka.stream.Materializer
import akka.testkit.TestKit
import akka.util.ByteString
import com.typesafe.config.ConfigFactory
import io.grpc.{ Status, StatusRuntimeException }
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class GrpcMarshallingMaxSizeSpec
    extends TestKit(
      ActorSystem(
        "GrpcMarshallingMaxSizeSpec",
        ConfigFactory.parseString("akka.grpc.server.max-inbound-message-size = 100")))
    with AnyWordSpecLike
    with Matchers
    with ScalaFutures {

  private val contentType: ContentType = MediaType.applicationBinary("grpc+proto", MediaType.Compressible).toContentType

  private def request(payloadSize: Int) =
    HttpRequest(
      HttpMethods.POST,
      entity = HttpEntity(
        contentType,
        AbstractGrpcProtocol.encodeFrameData(ByteString(new Array[Byte](payloadSize)), false, false)))

  "negotiated" should {
    "apply the configured server limit" in {
      val mat = Materializer(system)
      def read(size: Int) =
        GrpcMarshalling
          .negotiated(
            request(size),
            (r, _) => request(size).entity.dataBytes.via(r.dataFrameDecoder).runFold(0)(_ + _.size)(mat),
            mat)
          .get

      read(100).futureValue shouldBe 100
      val failure = read(101).failed.futureValue
      failure.asInstanceOf[StatusRuntimeException].getStatus.getCode shouldBe Status.Code.RESOURCE_EXHAUSTED
    }

    "apply the configured server limit in unmarshal(req) and unmarshalStream(req)" in {
      implicit val mat: Materializer = Materializer(system)
      implicit val serializer: akka.grpc.ProtobufSerializer[ByteString] = new akka.grpc.ProtobufSerializer[ByteString] {
        override def serialize(t: ByteString): ByteString = t
        override def deserialize(bytes: ByteString): ByteString = bytes
      }

      GrpcMarshalling.unmarshal[ByteString](request(100)).futureValue should have size 100
      val unaryFailure = GrpcMarshalling.unmarshal[ByteString](request(101)).failed.futureValue
      unaryFailure.asInstanceOf[StatusRuntimeException].getStatus.getCode shouldBe Status.Code.RESOURCE_EXHAUSTED

      val stream = GrpcMarshalling.unmarshalStream[ByteString](request(101)).futureValue
      val streamFailure = stream.runWith(akka.stream.scaladsl.Sink.seq).failed.futureValue
      streamFailure.asInstanceOf[StatusRuntimeException].getStatus.getCode shouldBe Status.Code.RESOURCE_EXHAUSTED
    }
  }
}
