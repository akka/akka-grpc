/*
 * Copyright (C) 2018-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.scaladsl

import io.grpc.Status

import scala.concurrent.Future
import scala.util.{ Failure, Success, Try }

import akka.NotUsed
import akka.actor.ActorSystem
import akka.actor.ClassicActorSystemProvider
import akka.annotation.InternalApi
import akka.grpc._
import akka.grpc.GrpcProtocol.{ GrpcProtocolReader, GrpcProtocolWriter }
import akka.grpc.internal._
import akka.http.scaladsl.model.{ HttpEntity, HttpRequest, HttpResponse, Uri }
import akka.stream.Materializer
import akka.stream.scaladsl.Source
import akka.util.ByteString

object GrpcMarshalling {
  // keeps the entity of a rejected request readable, a later route alternative may read it
  def unmarshal[T](req: HttpRequest)(implicit u: ProtobufSerializer[T], mat: Materializer): Future[T] = {
    negotiatedWithLimit(
      req,
      (r, _) => {
        implicit val reader: GrpcProtocolReader = r
        unmarshal(req.entity)
      },
      serverMaxMessageSize(mat)).getOrElse(throw new GrpcServiceException(Status.UNIMPLEMENTED))
  }

  // keeps the entity of a rejected request readable, a later route alternative may read it
  def unmarshalStream[T](
      req: HttpRequest)(implicit u: ProtobufSerializer[T], mat: Materializer): Future[Source[T, NotUsed]] = {
    negotiatedWithLimit(
      req,
      (r, _) => {
        implicit val reader: GrpcProtocolReader = r
        unmarshalStream(req.entity)
      },
      serverMaxMessageSize(mat)).getOrElse(throw new GrpcServiceException(Status.UNIMPLEMENTED))
  }

  /**
   * Does not touch the request entity when negotiation rejects the request, so the caller can pass the request on.
   * Otherwise the caller must discard the entity. `negotiated(req, f, mat)` does that.
   *
   * Uses the default maximum message size, not `akka.grpc.server.max-inbound-message-size`,
   * because there is no actor system to read it from.
   */
  def negotiated[T](req: HttpRequest, f: (GrpcProtocolReader, GrpcProtocolWriter) => Future[T]): Option[Future[T]] =
    negotiatedWithLimit(req, f, GrpcProtocol.DefaultMaxMessageSize)

  private def serverMaxMessageSize(mat: Materializer): Int =
    GrpcServerSettings(mat.system).maxInboundMessageSize

  private def negotiatedWithLimit[T](
      req: HttpRequest,
      f: (GrpcProtocolReader, GrpcProtocolWriter) => Future[T],
      maxMessageSize: Int): Option[Future[T]] =
    GrpcProtocol.negotiate(req, maxMessageSize).map {
      case (Success(reader), writer) => f(reader, writer)
      case (Failure(ex), _)          => Future.failed(ex)
    }

  /**
   * Like `negotiated(req, f)`, but also discards the request entity when negotiation rejects the request.
   */
  def negotiated[T](
      req: HttpRequest,
      f: (GrpcProtocolReader, GrpcProtocolWriter) => Future[T],
      mat: Materializer): Option[Future[T]] =
    GrpcProtocol.negotiate(req, serverMaxMessageSize(mat)) match {
      case Some((Success(reader), writer)) => Some(f(reader, writer))
      case Some((Failure(ex), _)) =>
        req.discardEntityBytes(mat)
        Some(Future.failed(ex))
      case None =>
        req.discardEntityBytes(mat)
        None
    }

  def unmarshal[T](data: Source[ByteString, Any])(
      implicit u: ProtobufSerializer[T],
      mat: Materializer,
      reader: GrpcProtocolReader): Future[T] = {
    data.via(reader.dataFrameDecoder).map(MalformedInput.deserialize(u, _)).runWith(SingleParameterSink())
  }
  def unmarshal[T](
      entity: HttpEntity)(implicit u: ProtobufSerializer[T], mat: Materializer, reader: GrpcProtocolReader): Future[T] =
    entity match {
      case HttpEntity.Strict(_, data) =>
        Future.fromTry(Try(MalformedInput.deserialize(u, reader.decodeSingleFrame(data))))
      case _ => unmarshal(entity.dataBytes)
    }

  def unmarshalStream[T](data: Source[ByteString, Any])(
      implicit u: ProtobufSerializer[T],
      mat: Materializer,
      reader: GrpcProtocolReader): Future[Source[T, NotUsed]] = {
    Future.successful(
      data
        .mapMaterializedValue(_ => NotUsed)
        .via(reader.dataFrameDecoder)
        .map(MalformedInput.deserialize(u, _))
        // In gRPC we signal failure by returning an error code, so we
        // don't want the cancellation bubbled out
        .via(new CancellationBarrierGraphStage))
  }

  def unmarshalStream[T](entity: HttpEntity)(
      implicit u: ProtobufSerializer[T],
      mat: Materializer,
      reader: GrpcProtocolReader): Future[Source[T, NotUsed]] =
    unmarshalStream(entity.dataBytes)

  def marshal[T](
      e: T = Identity,
      eHandler: ActorSystem => PartialFunction[Throwable, Trailers] = GrpcExceptionHandler.defaultMapper)(
      implicit m: ProtobufSerializer[T],
      writer: GrpcProtocolWriter,
      system: ClassicActorSystemProvider): HttpResponse =
    GrpcResponseHelpers.responseForSingleElement(e, eHandler)

  def marshalStream[T](
      e: Source[T, NotUsed],
      eHandler: ActorSystem => PartialFunction[Throwable, Trailers] = GrpcExceptionHandler.defaultMapper)(
      implicit m: ProtobufSerializer[T],
      writer: GrpcProtocolWriter,
      system: ClassicActorSystemProvider): HttpResponse = {
    GrpcResponseHelpers(e, eHandler)
  }

  @InternalApi
  def marshalRequest[T](
      uri: Uri,
      e: T,
      eHandler: ActorSystem => PartialFunction[Throwable, Trailers] = GrpcExceptionHandler.defaultMapper)(
      implicit m: ProtobufSerializer[T],
      writer: GrpcProtocolWriter,
      system: ClassicActorSystemProvider): HttpRequest =
    marshalStreamRequest(uri, Source.single(e), eHandler)

  @InternalApi
  def marshalStreamRequest[T](
      uri: Uri,
      e: Source[T, NotUsed],
      eHandler: ActorSystem => PartialFunction[Throwable, Trailers] = GrpcExceptionHandler.defaultMapper)(
      implicit m: ProtobufSerializer[T],
      writer: GrpcProtocolWriter,
      system: ClassicActorSystemProvider): HttpRequest =
    GrpcRequestHelpers(uri, List.empty, e, eHandler)

}
