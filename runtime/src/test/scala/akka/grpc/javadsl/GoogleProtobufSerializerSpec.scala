/*
 * Copyright (C) 2021-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.javadsl

import akka.util.{ ByteString => AkkaByteString }
import com.google.protobuf.{ ByteString, Any => ProtobufAny }
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class GoogleProtobufSerializerSpec extends AnyWordSpec with Matchers {
  "Google protobuf serializer" should {
    "successfully serialize and deserialize a protobuf Any object" in {
      val anySerializer = new GoogleProtobufSerializer(ProtobufAny.parser())

      val obj = ProtobufAny.newBuilder().setTypeUrl("asdf").setValue(ByteString.copyFromUtf8("ASDF")).build()
      val serialized = anySerializer.serialize(obj)
      val deserialized = anySerializer.deserialize(serialized)
      deserialized should be(obj)
    }

    "deserialize from any layout of the bytes, without keeping the array it read from" in {
      val serializer = new GoogleProtobufSerializer(ProtobufAny.parser())
      val obj = ProtobufAny.newBuilder().setTypeUrl("asdf").setValue(ByteString.copyFromUtf8("ASDF" * 100)).build()
      val bytes = obj.toByteArray

      val array = bytes.clone()
      val fromArray = serializer.deserialize(AkkaByteString.fromArrayUnsafe(array))
      java.util.Arrays.fill(array, 0.toByte)
      fromArray should be(obj)

      val padded = Array.fill[Byte](7)(1) ++ bytes ++ Array.fill[Byte](5)(2)
      serializer.deserialize(AkkaByteString.fromArrayUnsafe(padded).slice(7, 7 + bytes.length)) should be(obj)

      val (first, second) = AkkaByteString.fromArrayUnsafe(bytes.clone()).splitAt(10)
      serializer.deserialize(first ++ second) should be(obj)
      serializer.deserialize(AkkaByteString.empty) should be(ProtobufAny.getDefaultInstance)
    }
  }
}
