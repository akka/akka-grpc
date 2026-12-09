/*
 * Copyright (C) 2018-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import io.grpc.Status
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class GrpcEntityHelpersSpec extends AnyWordSpec with Matchers {

  "GrpcEntityHelpers.statusHeaders" should {
    "percent-encode the status description in grpc-message" in {
      val status = Status.INTERNAL.withDescription("Fehler: größer als 5% \n 𐀁")
      val message = GrpcEntityHelpers.statusHeaders(status).find(_.lowercaseName == "grpc-message")

      message.map(_.value) should be(Some("Fehler: gr%C3%B6%C3%9Fer als 5%25 %0A %F0%90%80%81"))
    }

    "not decode a description that looks percent-encoded" in {
      val status = Status.INTERNAL.withDescription("100%41")
      val message = GrpcEntityHelpers.statusHeaders(status).find(_.lowercaseName == "grpc-message")

      message.map(_.value) should be(Some("100%2541"))
    }
  }
}
