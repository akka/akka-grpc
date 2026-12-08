/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.grpc.internal

import com.google.protobuf.Descriptors.FileDescriptor;

import akka.annotation.InternalStableApi
import akka.grpc.ServiceDescription

/**
 * INTERNAL API
 */
// Instantiated by generated code.
@InternalStableApi
class ServiceDescriptionImpl(val name: String, val descriptor: FileDescriptor) extends ServiceDescription
