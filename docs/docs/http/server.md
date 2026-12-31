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
import com.ditchoom.http.h1.H1ServerSettings
import com.ditchoom.http.serving.HttpServerOptions
import com.ditchoom.http.serving.bindHttp
import com.ditchoom.sansio.Fields

val options =
    HttpServerOptions.Default
        .withIdleWait(Deadline.Within(60.seconds)) // both versions
        .withHttp1(H1ServerSettings.Default.withHeadWait(Deadline.Within(5.seconds)))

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

## Which version a client gets

| The client | With TLS | In clear text (`ServerTls.Plaintext`) |
|---|---|---|
| offers `h2` through ALPN | HTTP/2 | |
| offers `http/1.1`, or nothing | HTTP/1.1 | |
| offers only other protocols | refused in the handshake | |
| begins with the HTTP/2 preface | | HTTP/2 |
| begins with anything else | | HTTP/1.1 |

In clear text the first byte that is not the preface's decides, so a client of HTTP/1.1 never waits. A client that says nothing is closed after
HTTP/1.1's `idleWait`, and one that stops inside the preface after its `headWait`. There is no upgrade from HTTP/1.1 (`h2c`): RFC 9113 dropped it.

A handler that needs what only a stream of HTTP/2 has asks for it: `this is Http2ServerExchange`.

## Ending

`stopAccepting()` lets every request in flight finish. The clients hear it in their version's words, a GOAWAY or `Connection: close`.
`drain(over, each)` does the same with a limit, spread over a time, and answers what it had to cut. The end of the owner has a limit too.
