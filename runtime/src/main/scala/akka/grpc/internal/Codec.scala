/*
 * Copyright (C) 2018-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import akka.annotation.InternalStableApi
import akka.util.ByteString
import akka.grpc.GrpcServiceException
import io.grpc.Status

object Codec {
  private[grpc] def messageTooLarge(maxSize: Int): GrpcServiceException =
    new GrpcServiceException(Status.RESOURCE_EXHAUSTED.withDescription(s"gRPC message exceeds maximum size $maxSize"))
}

// Passed to newReader and newWriter. Implemented only by Identity and Gzip in akka-grpc.
@InternalStableApi
abstract class Codec {
  val name: String

  def compress(bytes: ByteString): ByteString
  def uncompress(bytes: ByteString): ByteString

  /**
   * Process the given frame bytes, uncompress if the compression bit is set. Identity
   * codec will fail with a [[io.grpc.StatusException]] if the compressedBit is set.
   */
  def uncompress(compressedBitSet: Boolean, bytes: ByteString): ByteString

  /**
   * Like [[uncompress(Boolean, ByteString)]] but fails with a RESOURCE_EXHAUSTED
   * [[akka.grpc.GrpcServiceException]] if the uncompressed data is larger than `maxSize`.
   */
  def uncompress(compressedBitSet: Boolean, bytes: ByteString, maxSize: Int): ByteString = {
    val result = uncompress(compressedBitSet, bytes)
    if (result.size > maxSize) throw Codec.messageTooLarge(maxSize)
    result
  }

  def isCompressed: Boolean = this != Identity
}
