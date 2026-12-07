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

  /**
   * Accepts padded and unpadded input. Each run of '=' ends a segment that is decoded on its own,
   * so concatenated padded segments are accepted.
   */
  def decodeLenient(bytes: ByteString): ByteString = {
    val padding = '='.toByte
    val result = ByteString.newBuilder
    var rest = bytes
    while (rest.nonEmpty) {
      val pad = rest.indexOf(padding)
      if (pad < 0) {
        result ++= rest.decodeBase64
        rest = ByteString.empty
      } else {
        result ++= rest.take(pad).decodeBase64
        rest = rest.drop(pad).dropWhile(_ == padding)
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
          push(out, DecodeBase64.decodeLenient(decodeBytes))
          buffer = remaining
        } else {
          pull(in)
        }
      }

      override def onUpstreamFinish(): Unit = {
        if (buffer.nonEmpty) {
          if (isAvailable(out)) {
            push(out, DecodeBase64.decodeLenient(buffer))
            buffer = ByteString.empty
          }
        } else {
          completeStage()
        }
      }

      override def onPull(): Unit = {
        if (isClosed(in)) {
          if (buffer.nonEmpty) {
            push(out, DecodeBase64.decodeLenient(buffer))
            buffer = ByteString.empty
          } else {
            completeStage()
          }
        } else pull(in)
      }

      setHandlers(in, out, this)
    }
}
