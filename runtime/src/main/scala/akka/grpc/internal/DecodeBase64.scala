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
    val result = ByteString.newBuilder
    var rest = bytes
    while (rest.nonEmpty) {
      val pad = rest.indexOf(padding)
      if (pad < 0) {
        result ++= rest.decodeBase64
        rest = ByteString.empty
      } else {
        val end = pad + rest.drop(pad).takeWhile(_ == padding).length
        if (!validPadding(pad, end - pad) || (end < rest.length && end % 4 != 0))
          throw new IllegalArgumentException("Invalid base64 padding")
        result ++= rest.take(pad).decodeBase64
        rest = rest.drop(end)
      }
    }
    result.result()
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

      override def onPush(): Unit = {
        buffer ++= grab(in)

        val length = buffer.length
        val decodeLength = length - length % 4

        if (decodeLength > 0) {
          val (decodeBytes, remaining) = buffer.splitAt(decodeLength)
          push(out, DecodeBase64.decodeSegments(decodeBytes))
          buffer = remaining
        } else {
          pull(in)
        }
      }

      override def onUpstreamFinish(): Unit = {
        if (buffer.nonEmpty) {
          if (isAvailable(out)) {
            push(out, DecodeBase64.decodeSegments(buffer))
            buffer = ByteString.empty
          }
        } else {
          completeStage()
        }
      }

      override def onPull(): Unit = {
        if (isClosed(in)) {
          if (buffer.nonEmpty) {
            push(out, DecodeBase64.decodeSegments(buffer))
            buffer = ByteString.empty
          } else {
            completeStage()
          }
        } else pull(in)
      }

      setHandlers(in, out, this)
    }
}
