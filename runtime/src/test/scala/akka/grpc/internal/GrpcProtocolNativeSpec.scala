/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import akka.actor.ActorSystem
import akka.grpc.GrpcProtocol.Frame
import akka.stream.scaladsl.Source
import akka.stream.testkit.scaladsl.TestSink
import akka.testkit.TestKit
import akka.util.ByteString
import io.grpc.{ Status, StatusException }
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class GrpcProtocolNativeSpec extends TestKit(ActorSystem("GrpcProtocolNativeSpec")) with AnyWordSpecLike with Matchers {

  private val reader = GrpcProtocolNative.newReader(Identity)

  // frame type 0 followed by a 4 byte big-endian length that is negative as a signed Int
  private val negativeLengthHeader = ByteString(0, 0x80, 0, 0, 0)

  "GrpcProtocolNative reader" should {
    "fail the stream on a frame length above Int.MaxValue" in {
      val failure =
        Source.single(negativeLengthHeader).via(reader.frameDecoder).runWith(TestSink[Frame]()).request(1).expectError()
      failure shouldBe a[StatusException]
      failure.asInstanceOf[StatusException].getStatus.getCode shouldBe Status.Code.INTERNAL
    }

    "reject a frame length above Int.MaxValue in a strict message" in {
      a[StatusException] should be thrownBy reader.decodeSingleFrame(negativeLengthHeader ++ ByteString(1, 2, 3))
    }
  }
}
