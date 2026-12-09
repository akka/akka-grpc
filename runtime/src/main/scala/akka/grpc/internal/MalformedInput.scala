/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import akka.annotation.InternalApi
import akka.grpc.ProtobufSerializer
import akka.util.ByteString
import com.google.protobuf.InvalidProtocolBufferException
import io.grpc.{ Status, StatusRuntimeException }

/**
 * INTERNAL API
 *
 * Failures caused by a malformed request message. They are converted to a status at the place where the
 * input is read, so the exception handler can answer them without logging an error.
 */
@InternalApi private[akka] object MalformedInput {
  def exception(description: String, cause: Throwable = null): StatusRuntimeException =
    Status.INTERNAL.withDescription(description).withCause(cause).asRuntimeException()

  def deserialize[T](serializer: ProtobufSerializer[T], bytes: ByteString): T =
    try serializer.deserialize(bytes)
    catch { case e: InvalidProtocolBufferException => throw exception("Invalid protobuf message", e) }
}
