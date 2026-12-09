/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import akka.NotUsed
import akka.annotation.InternalApi
import akka.stream.scaladsl.Flow
import akka.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler }
import akka.stream.{ Attributes, FlowShape, Inlet, Outlet }
import akka.util.ByteString
import io.grpc.StatusRuntimeException

import java.nio.charset.StandardCharsets

/**
 * INTERNAL API
 */
@InternalApi private[akka] object DecodeBase64 {
  def apply(): Flow[ByteString, ByteString, NotUsed] =
    Flow[ByteString].via(new DecodeBase64)

  private val padding = '='.toByte

  /**
   * Whether a run of `run` padding characters can follow `data` characters of a group of four.
   */
  private def validPadding(data: Int, run: Int): Boolean = data % 4 >= 2 && run <= 4 - data % 4

  /**
   * Decodes a single value. Padding is optional, and only valid at the end, after a partial group of four.
   */
  def decodeLenient(bytes: ByteString): ByteString = {
    val pad = bytes.indexOf(padding)
    if (pad < 0) bytes.decodeBase64
    else {
      if (bytes.drop(pad).exists(_ != padding) || !validPadding(pad, bytes.length - pad))
        throw new IllegalArgumentException("Invalid base64 padding")
      bytes.take(pad).decodeBase64
    }
  }

  /**
   * Decodes a body made of padded segments, as sent by clients that encode each chunk on its own,
   * followed by an optional unpadded or partially padded last one. Padding must end a group of four,
   * unless it is at the end of the input, so decoding does not depend on how the input is split into chunks.
   */
  def decodeSegments(bytes: ByteString): ByteString = {
    // Slicing a ByteString of several buffers walks the buffer list, so copy it into one array once.
    // Searching a String is much faster than ByteString.indexOf, which reads one byte at a time
    val compact = bytes match {
      case rope: ByteString.ByteStrings => rope.compact
      case single                       => single
    }
    val text = compact.decodeString(StandardCharsets.ISO_8859_1)
    val firstPad = text.indexOf('=')
    if (firstPad < 0) compact.decodeBase64
    else {
      val result = ByteString.newBuilder
      var from = 0
      var pad = firstPad
      while (from < text.length) {
        if (pad < 0) {
          result ++= compact.drop(from).decodeBase64
          from = text.length
        } else {
          var end = pad
          while (end < text.length && text.charAt(end) == '=') end += 1
          if (!validPadding(pad - from, end - pad) || (end < text.length && (end - from) % 4 != 0))
            throw new IllegalArgumentException("Invalid base64 padding")
          result ++= compact.slice(from, pad).decodeBase64
          from = end
          pad = text.indexOf('=', from)
        }
      }
      result.result()
    }
  }

  /** Like `decodeSegments`, failing with an INTERNAL status for invalid input. */
  def decode(bytes: ByteString): ByteString =
    try decodeSegments(bytes)
    catch {
      case e: IllegalArgumentException => throw MalformedInput.exception("Invalid base64 message", e)
    }
}

/**
 * INTERNAL API
 */
@InternalApi private[akka] class DecodeBase64 extends GraphStage[FlowShape[ByteString, ByteString]] {
  private val in = Inlet[ByteString]("DecodeBase64.in")
  private val out = Outlet[ByteString]("DecodeBase64.out")

  override def initialAttributes = Attributes.name("DecodeBase64")

  final override val shape = FlowShape(in, out)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      private var buffer: ByteString = ByteString.empty

      private def decodeAndPush(bytes: ByteString): Unit =
        try push(out, DecodeBase64.decode(bytes))
        catch { case e: StatusRuntimeException => failStage(e) } // handled here, not thrown, to avoid an error log

      override def onPush(): Unit = {
        buffer ++= grab(in)

        val length = buffer.length
        val decodeLength = length - length % 4

        if (decodeLength > 0) {
          val (decodeBytes, remaining) = buffer.splitAt(decodeLength)
          decodeAndPush(decodeBytes)
          buffer = remaining
        } else {
          pull(in)
        }
      }

      override def onUpstreamFinish(): Unit = {
        if (buffer.nonEmpty) {
          if (isAvailable(out)) {
            decodeAndPush(buffer)
            buffer = ByteString.empty
          }
        } else {
          completeStage()
        }
      }

      override def onPull(): Unit = {
        if (isClosed(in)) {
          if (buffer.nonEmpty) {
            decodeAndPush(buffer)
            buffer = ByteString.empty
          } else {
            completeStage()
          }
        } else pull(in)
      }

      setHandlers(in, out, this)
    }
}
