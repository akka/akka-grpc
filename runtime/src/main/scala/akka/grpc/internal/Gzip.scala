/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import akka.annotation.InternalStableApi
import java.io.{ ByteArrayInputStream, ByteArrayOutputStream, IOException }
import java.util.zip.{ GZIPInputStream, GZIPOutputStream }

import akka.util.ByteString

// Used as a value, passed to newReader and newWriter.
@InternalStableApi
object Gzip extends Codec {
  override val name: String = "gzip"

  override def compress(uncompressed: ByteString): ByteString = {
    val baos = new ByteArrayOutputStream(uncompressed.size)
    val gzos = new GZIPOutputStream(baos)
    try gzos.write(uncompressed.toArray)
    finally gzos.close()
    ByteString.fromArrayUnsafe(baos.toByteArray)
  }

  override def uncompress(compressed: ByteString): ByteString = uncompress(compressed, Int.MaxValue)

  private def uncompress(compressed: ByteString, maxSize: Int): ByteString =
    try {
      val gzis = new GZIPInputStream(new ByteArrayInputStream(compressed.toArray))

      val baos = new ByteArrayOutputStream(compressed.size)
      val buffer = new Array[Byte](32 * 1024)
      try {
        var read = gzis.read(buffer)
        while (read != -1) {
          if (baos.size.toLong + read > maxSize) throw Codec.messageTooLarge(maxSize)
          baos.write(buffer, 0, read)
          read = gzis.read(buffer)
        }
      } finally gzis.close()
      ByteString.fromArrayUnsafe(baos.toByteArray)
    } catch {
      case e: IOException => throw MalformedInput.exception("Failed to decompress gzip message", e)
    }

  override def uncompress(compressedBitSet: Boolean, bytes: ByteString): ByteString =
    if (compressedBitSet) uncompress(bytes)
    else bytes

  override def uncompress(compressedBitSet: Boolean, bytes: ByteString, maxSize: Int): ByteString =
    if (compressedBitSet) uncompress(bytes, maxSize)
    else if (bytes.size > maxSize) throw Codec.messageTooLarge(maxSize)
    else bytes
}
