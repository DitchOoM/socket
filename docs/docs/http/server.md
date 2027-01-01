---
sidebar_position: 9
title: Server
---

# Server

`bindHttp` serves HTTP/1.1 and HTTP/2 on one port, with one handler. It does not include HTTP/3, which runs on QUIC and has a bind of its own,
[`bindHttp3`](../http3/intro.md#server). `bindHttp2` is HTTP/2 alone.

```kotlin given="identity: TlsIdentity"
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Status
import com.ditchoom.buffer.KiB
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerLimits
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.http.serving.bindHttp
import com.ditchoom.sansio.Fields

val options =
    HttpServerOptions.Default
        .withWaits(ServerWaits.Default.withHead(5.seconds).withIdle(60.seconds))
        .withLimits(ServerLimits.Default.withUnreadBody(256.KiB))

bindHttp(BindTo.Ephemeral, TlsServerConfig.of(identity), options) {
    println("listening on $port")
    serve { // until this block is cancelled
        val version = request.head.version
        when (request.head.target.text) {
            "/hello" ->
                respond(Status.Ok, Fields.Empty) {
                    write { writeText(if (version == HttpVersion.Http2) "hello on a stream" else "hello") }
                        .fold({ }, { println("the client is gone: $it") })
                }
            else -> respond(Status.NotFound)
        }
    }
}
```

## A bind without a block: who runs `serve`, who ends it

`bindHttp { ... }` with a block serves inside the block and stops accepting when the block ends. `owner.bindHttp(at, tls)` and `owner.bindHttp3(engine, at, tls)`
without a block answer the **listener** and nothing else: `Outcome<HttpListener<ServerExchange>, NotBound>` (`Outcome<Http3Listener, NotBound>`). The port is
bound, a client that comes waits, and **nothing is answered until `serve { }` runs**. `serve` suspends for as long as the server lives, so somebody has to give it
a coroutine, and that is you:

- **Who launches it.** The caller: `scope.launch { listener.serve { ... } }` on a scope of yours (an app's, a service's, a test's). The owner does not start it, and a
  server that ends without `serve` ever being called is told to the observer (`ServerNeverServed`).
- **Who owns it.** The owner that bound it owns the server and its connections, not the coroutine of `serve`.
- **Who closes it.** Any of three, and the first is the one to use: `listener.stopAccepting()` (requests in flight finish, clients are told in their version's
  words, and `serve` returns); `listener.drain(over)` for a rolling deploy; or `owner.shutdown()`, which ends everything the owner has, this server included.
  Cancelling the `serve` job is `stopAccepting()` in the background.

```kotlin given="owner: ConnectionScope, appScope: CoroutineScope, identity: TlsIdentity"
import com.ditchoom.http.serving.bindHttp
import com.ditchoom.http.h3.server.bindHttp3

// HTTP/1.1 and HTTP/2 on one TCP port, HTTP/3 on the same number over UDP
val tcp = owner.bindHttp(BindTo.Ephemeral, TlsServerConfig.of(identity)).orReturn { return Outcome.failed(it) }
val quic = owner.bindHttp3(Quiche, BindTo.Ephemeral, QuicTlsConfig.of(identity)).orReturn { return Outcome.failed(it) }
val serving =
    listOf(
        appScope.launch { tcp.serve { respond(Status.NoContent) } },
        appScope.launch { quic.serve { respond(Status.NoContent) } },
    )
println("listening on ${tcp.port} and ${quic.port}")
// ... the app runs ...
tcp.stopAccepting()
quic.stopAccepting()
serving.forEach { it.join() } // both serve calls have returned
```

The handler is the same function for every version (`ServerExchange.() -> Responded`), so the two `serve` blocks above can call one function. There is no
call that serves all three versions on one port yet: it is two binds, as above.

## Which version a client gets

| The client | With TLS | In clear text (`ServerTls.Plaintext`) |
|---|---|---|
| offers `h2` through ALPN | HTTP/2 | |
| offers `http/1.1`, or nothing | HTTP/1.1 | |
| offers only other protocols | refused in the handshake | |
| begins with the HTTP/2 preface | | HTTP/2 |
| begins with anything else | | HTTP/1.1 |

In clear text the first byte that is not the preface's decides, so a client of HTTP/1.1 never waits. A client that says nothing is closed after
`ServerWaits.idle`, and one that stops inside the preface after `ServerWaits.head`. There is no upgrade from HTTP/1.1 (`h2c`): RFC 9113 dropped it.

A handler that needs what only a stream of HTTP/2 has asks for it: `this is Http2ServerExchange`.

## Options

`HttpServerOptions` is one type for every version, and `bindHttp`, `bindHttp2` and `bindHttp3` take it. It has the waits and the limits.

| `ServerWaits` | The server waits for | Default |
|---|---|---|
| `head` | the whole head of a request, from its first byte | 30 s |
| `content` | the next byte of a request's content | 60 s |
| `write` | the client to take anything of what is sent | 60 s |
| `idle` | the next request on a connection that carries none | 2 min |

`Deadline.UntilClosed` is no limit. A WebTransport session, a tunnel and any request that is not answered keep their connection from being idle, however quiet they are. The wait for content stands
still while the server itself reads nothing, so a slow handler is never charged to its client.

| `ServerLimits` | Bounds | Default |
|---|---|---|
| `head` | the bytes and the fields of a head, and of trailers | 64 KiB, 256 fields |
| `unreadBody` | what a client may have sent of a body that the handler has not read | 1 MiB |

Past `unreadBody` the client waits, and goes on as the handler reads: a body of any size is served. Each version slows its client in its way.

- **HTTP/1.1** stops reading the connection. It holds whole read buffers, so a connection keeps a little more: about 1.5 MiB for 1 MiB, and about 320 KiB for the smallest bound.
  While it does not read it cannot see that the client left either: a handler that waits hears of it when it reads on or writes.
- **HTTP/2** gives every stream a window of this size. All streams together have `H2ServerSettings.connectionWindow`, 16 MiB, or `unreadBody` when that is larger.
- **HTTP/3** begins every stream with a window of this size, and QUIC widens it while the handler keeps up. Flow control of your own in the `QuicServerOptions` comes first.

What one version has alone is put on top, and only a bind that has a use for it takes the result:

```kotlin given="identity: TlsIdentity"
import com.ditchoom.buffer.KiB
import com.ditchoom.http.Status
import com.ditchoom.http.h1.H1ServerSettings
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.server.bindHttp2
import com.ditchoom.http.h3.server.H3ServerSettings
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.http.h3.server.withHttp3
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.http.serving.bindHttp
import com.ditchoom.http.serving.withHttp1
import com.ditchoom.http.serving.withHttp2

val shared = HttpServerOptions.Default.withWaits(ServerWaits.Default.withIdle(30.seconds))
val both = shared.withHttp2(H2ServerSettings.Default.withMaxConcurrentStreams(250))

bindHttp(BindTo.Ephemeral, TlsServerConfig.of(identity), both.withHttp1(H1ServerSettings.Default.withMaxInFlight(4))) { serve { respond(Status.NoContent) } }
bindHttp2(BindTo.Ephemeral, TlsServerConfig.of(identity), both) { serve { respond(Status.NoContent) } }
bindHttp3(Quiche, BindTo.Ephemeral, QuicTlsConfig.of(identity), shared.withHttp3(H3ServerSettings.Default.withQpackCapacity(4.KiB))) {
    serve { respond(Status.NoContent) }
}
```

How long one write of a handler may take is `TransportConfig.withWritePolicy`, as on every connection.

## Ending

`stopAccepting()` lets every request in flight finish. The clients hear it in their version's words, a GOAWAY or `Connection: close`.
`drain(over, each)` does the same with a limit, spread over a time, and answers what it had to cut. The end of the owner has a limit too.
