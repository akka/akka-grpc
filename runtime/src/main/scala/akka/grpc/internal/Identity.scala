/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import akka.annotation.InternalStableApi
import akka.util.ByteString
import io.grpc.{ Status, StatusException }

// Used as a value, passed to newReader and newWriter.
@InternalStableApi
object Identity extends Codec {
  override val name = "identity"

  override def compress(bytes: ByteString): ByteString = bytes

  override def uncompress(bytes: ByteString): ByteString = bytes

  override def uncompress(compressedBitSet: Boolean, bytes: ByteString): ByteString =
    if (compressedBitSet)
      throw new StatusException(
        Status.INTERNAL.withDescription("Compressed-Flag bit is set, but a compression encoding is not specified"))
    else bytes
}
