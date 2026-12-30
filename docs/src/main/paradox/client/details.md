# Details

## Client Lifecycle

Instances of the generated client may be long-lived and can be used concurrently.
You can keep the client running until your system terminates, or close it earlier. To
avoid leaking in the latter case, you should call `.close()` on the client.

When the connection breaks, the client will try reconnecting to the server automatically.  On each reconnection 
attempt, If a connection the `ServiceDiscovery` will be used and a new host may be found.

When using client-side @ref[load balancing](details.md#load-balancing) the reconnection loop will run indefinitely.

When using a direct client (not load balanced) when the connection breaks you can set up a maximum number 
of failed connection attempts.  If that limit is reached, the client gives up. The default number of attempts is
infinite and configurable via `GrpcClientSettings`'s `connectionAttempts`. Failed attempts are counted as follows:

* Each time the channel enters the `TRANSIENT_FAILURE` state counts as one failed attempt. The channel keeps
  retrying in the background while in that state, so for example a refused connection, a TLS failure or a name
  that does not resolve counts only once for as long as the problem lasts.
* When the client stays in the `CONNECTING` state for longer than `connecting-timeout` (Netty client only), for
  example because the TCP connection is accepted but the TLS/HTTP2 handshake never completes, the attempt is
  abandoned, counted as a failed attempt, and a new attempt is started. Since Netty's own TCP connect timeout of 30 seconds is longer than the default
  `connecting-timeout`, this also covers a TCP connection that is never answered.
* The count is reset when the client becomes connected.

When the client gives up it is shut down, also if it had been connected before. Calls waiting for a connection
fail with status `UNAVAILABLE`, later calls on the client fail with status `UNAVAILABLE` with the
`ClientConnectionException` as cause, and a new client must be created to connect again.

The client offers a method `closed()` that returns a @scala[`Future`]@java[`CompletionStage`] 
that will complete once the client is explicitly closed after invoking `close()`.  The returned @scala[`Future`]@java[`CompletionStage`]
will instead complete with a `ClientConnectionException` failure when the client gives up because the maximum number
of `connectionAttempts` was reached.

## Shared Channels

By default, each instance of a generated client creates a separate HTTP connection to the server. If the server
supports multiple services, you may want to allow multiple generated clients to share a single connection.

To do this, create a @apidoc[GrpcChannel] by passing @apidoc[GrpcClientSettings] to the apply method. You can then
use the GrpcChannel instance to create multiple generated clients; each client will use the provided channel to 
communicate with the server.

When using a shared channel, the client lifecycle changes slightly. Like the generated client, `GrpcChannel` offers 
`close` and `closed` methods; these can be used to explicitly close the connection to the server and detect when the
connection has been closed or shutdown due to errors, respectively. When you are done communicating with the server,
you should call `close` on the channel, rather than the individual clients. Calling `close` on a generated client 
that was created with a shared channel will throw a @apidoc[GrpcClientCloseException].

## Channel laziness

The Netty based channel backing a client will only actually connect once the client sees a first request. It is possible
to configure it to eagerly connect as soon as the client, or channel, is created by setting `eager-connection = true` or
programmatically through @apidoc[GrpcClientSettings] `withEagerConnection`.

If the client does not see any traffic it will transition to an idle state, and close the connection, after 5 minutes. 
You can find some more details about the Netty channel behavior in [the grpc connectivity-semantics-and-api docs](https://github.com/grpc/grpc/blob/master/doc/connectivity-semantics-and-api.md).

The Akka HTTP backed client always connects eagerly.

## Waiting calls

The Akka HTTP backed client queues up to 4242 calls that wait to be sent, shared by all clients that use the same
channel. Calls wait while the server is unreachable, or while the connection has no free HTTP/2 stream for them. When
the queue is full, for example after a large burst of calls, new calls fail with status `RESOURCE_EXHAUSTED`. The
Akka HTTP backed client does not apply deadlines, so a waiting call does not time out. Closing a client that has not
connected yet does not complete the calls that are ongoing.

## Maximum message size

Inbound messages larger than `max-inbound-message-size` (default 16 MiB) fail the call. Set it in the client
configuration or with @apidoc[GrpcClientSettings] `withMaxInboundMessageSize`. It applies to both the Netty and the
Akka HTTP backend, to the compressed size and to the size after decompression.

The Akka HTTP backend fails the call with status `RESOURCE_EXHAUSTED`. The Netty backend does the same, except that
it reports `CANCELLED` when a compressed message is over the limit after decompression.

A limit set through `channelBuilderOverrides` takes precedence over this setting.

## Load balancing

When multiple endpoints are discovered for a gRPC client, currently one is
selected and used for all outgoing calls.

This approach, while naïve, in fact works well in many cases: when there
are multiple nodes available to handle requests, a server-side load balancer
is better-positioned to make decisions than any single client, as it can
take into account information from multiple clients, and sometimes even
lifecycle information (e.g. not forward requests to nodes that are scheduled
to shut down).

Client-side load balancing is desirable when you are using the default
`static` or the `grpc-dns` discovery mechanism. You can set the
`load-balancing-policy` client configuration option to `round_robin` to enable
the round_robin client-side load balancing strategy provided by grpc-java.

Note that load balancing is marked as [experimental](https://github.com/grpc/grpc-java/issues/1771) in grpc-java.

Client-side load balancing for other discovery mechanisms is
[not yet supported](https://github.com/akka/akka-grpc/issues/809).

## Request Metadata

Default request metadata, for example for authentication, can be provided through the
@apidoc[GrpcClientSettings] passed to the client when it is created, it will be the base metadata used for each request.

In some cases you will want to provide specific metadata to a single request, this can be done through the "lifted"
client API, each method of the service has an empty parameter list version (`.sayHello()`) on the client returning a @apidoc[SingleResponseRequestBuilder] or @apidoc[StreamResponseRequestBuilder].

After adding the required metadata the request is done by calling `invoke` with the request parameters.

Notice: method `addHeader` return a new object, you should use it like `String` or use it in the chain structure.

Scala
:  @@snip [GreeterClient.scala](/plugin-tester-scala/src/main/scala/example/myapp/helloworld/LiftedGreeterClient.scala) { #with-metadata }

Java
:  @@snip [GreeterClient.java](/plugin-tester-java/src/main/java/example/myapp/helloworld/LiftedGreeterClient.java) { #with-metadata }

## Call credentials

To add metadata that has to be computed for each call, such as a short-lived access token, set an
`io.grpc.CallCredentials` with @apidoc[GrpcClientSettings] `withCallCredentials`. Both the Netty and the Akka HTTP
backend ask it for metadata each time a request is sent, and add that to the request metadata.

Closing the client does not wait for calls whose credentials have not answered yet. Those calls are still sent if the
credentials answer later. The connection stays open until then.

With the Akka HTTP backend:

* While there are such calls, the future from `close()` also does not wait for other ongoing calls, so terminating
  the actor system right after it can fail them.
* If the client has not connected yet when it is closed, such calls are not sent and never complete.
* A call joins the queue of @ref:[waiting calls](#waiting-calls) when its credentials answer. If many answer at once,
  for example after a token refresh, the queue can fill up.
* It asks for the metadata when the call is made, which can be before it has connected. A short-lived token can
  expire while the call waits to be sent.
* `RequestInfo.getTransportAttrs` is empty.
* The `appExecutor` is the `akka.actor.default-blocking-io-dispatcher`.
* Deadlines are not supported, so a call stays pending until the credentials call `apply` or `fail`, or you cancel a
  server streaming or bidirectional streaming call.

## Rich error model

Beyond status codes you can also use the [Rich error model](https://grpc.io/docs/guides/error/#richer-error-model).

Extract the `GrpcServiceException` to access `code`, `message` and `details`.

Scala
:  @@snip [GreeterClient.scala](/interop-tests/src/test/scala/akka/grpc/scaladsl/RichErrorModelNativeSpec.scala) { #client_request }

Java
:  @@snip[RichErrorModelSpec](/plugin-tester-java/src/test/scala/example/myapp/helloworld/RichErrorModelNativeTest.java) { #client_request }

Please look @ref[here](../server/details.md) how to create errors with such details on the server side.
