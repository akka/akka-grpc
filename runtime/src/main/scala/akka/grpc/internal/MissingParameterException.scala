/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import akka.annotation.InternalStableApi

// Thrown by the decoder when the request has no message, caught (type matched) from outside akka-grpc.
@InternalStableApi
class MissingParameterException extends Throwable
