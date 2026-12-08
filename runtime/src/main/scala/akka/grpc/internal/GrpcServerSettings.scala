/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import akka.actor.{ ActorSystem, ExtendedActorSystem, Extension, ExtensionId, ExtensionIdProvider }
import akka.annotation.InternalApi
import akka.grpc.GrpcProtocol

/**
 * INTERNAL API
 */
@InternalApi
final class GrpcServerSettings(system: ActorSystem) extends Extension {
  val maxInboundMessageSize: Int =
    GrpcProtocol.maxMessageSizeFromConfig(system.settings.config, "akka.grpc.server.max-inbound-message-size")
}

/**
 * INTERNAL API
 */
@InternalApi
object GrpcServerSettings extends ExtensionId[GrpcServerSettings] with ExtensionIdProvider {
  override def lookup: ExtensionId[_ <: Extension] = this
  override def createExtension(system: ExtendedActorSystem): GrpcServerSettings = new GrpcServerSettings(system)
}
