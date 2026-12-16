---
sidebar_position: 1
title: HTTP/3
---

# HTTP/3

`http3` implements HTTP/3 (RFC 9114) — including QPACK header compression (RFC 9204), server
push (§4.6), and the WebTransport extension (RFC 9220) — on top of `quic`. It's a separate
artifact:

```kotlin
dependencies {
    implementation("com.ditchoom:http3:<latest-version>")
}
```

Its frames and QPACK, which need no QUIC, are in `http3`; `http3` brings it in.

A JVM (not Android) also needs QUIC's library for its host: see
[On a JVM, add the host's library](../quic/intro.md#on-a-jvm-add-the-hosts-library).

Like the rest of the stack, everything is scope-based: the connection (or server) lives for the
duration of your block and tears down on exit. HTTP/3 inherits QUIC's platform support — JVM/Android,
Linux native, and Apple; JS/wasmJs throw `UnsupportedOperationException`.

## Client: Request / Response

`withHttp3Connection` performs the QUIC handshake with the `h3` ALPN, bootstraps the HTTP/3 control
and QPACK streams, and hands you an `Http3Connection`:

```kotlin
import com.ditchoom.http.h3.client.request

val (status, text) = withHttp3Connection(Quiche, "example.com", port = 443) {
    request(Http3Request(method = "GET", authority = "example.com", path = "/")) {
        // `this` is the response, released when the block ends: nothing to close
        val text = StringBuilder()
        body.readEach { text.append(readString()) } // `body` is a ByteIn: every read verb works on it
        status to text.toString()
    }
}.orReturn { why -> return log("no connection: $why") }   // QuicRejected, Untrusted, NoCommonProtocol, Unreachable
```

For large or streamed responses, read the DATA frames as they arrive with `body.readEach { readInto(out) }` (the bytes are lent, so
the end is `End.PeerFinished` and a use after the block throws `LentAfterScope`) instead of `readFullBody()`. The block-less
`connection.request(request)` answers the response itself; close it. Trailing headers, if any, land in
`response.trailers`.

### Streaming a request body

To send a body incrementally instead of buffering it, use the lambda form — it hands you an
`Http3RequestBody` you write DATA frames into:

```kotlin
val response = request(
    method = "POST",
    authority = "example.com",
    path = "/upload",
) {
    // `this` is an Http3RequestBody — each write() sends one DATA frame, in order.
    // A write only borrows its buffer until it returns: you still own `part1` and `part2` and free them.
    write(part1)
    write(part2)
}
response.close() // the response's reader holds buffers until you close it
```

## Server

`withHttp3Server` binds a QUIC server and routes each request to your `onRequest` handler, which
receives an `Http3ServerExchange` (its `request` and `response`):

```kotlin
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.use
import com.ditchoom.buffer.pool.BufferPool

withHttp3Server(
    Quiche,
    port = 0, // ephemeral; read it back from `port`
    tlsConfig = QuicTlsConfig(certChainPath = "cert.pem", privKeyPath = "key.pem"),
    onRequest = {
        when (request.path) {
            "/hello" -> {
                // `send` writes the body but doesn't take ownership — `use { }` frees it after.
                // QUIC buffers must be native memory; `BufferPool.io` guarantees that.
                BufferPool.io.allocate(64).use { body ->
                    body.writeString("hello from h3", Charset.UTF8)
                    body.resetForRead()
                    response.send(
                        status = 200,
                        headers = listOf(QpackHeaderField("content-type", "text/plain")),
                        body = body,
                    )
                }
            }
            else -> response.send(404)
        }
    },
) {
    // `this` is the Http3Server; serve until this block is cancelled.
    awaitCancellation()
}
```

`response.send(...)` is the buffered convenience (headers + optional body + finish). For streamed
responses, call `sendHeaders(status, headers)`, then `writeBody(chunk)` per DATA frame, and finally
`sendTrailers(...)` if needed. Read a request body with `request.readFullBody()` or
`request.body`, a `ByteIn`: `request.body.readEach { readInto(out) }`.

### Server push (RFC 9114 §4.6)

From inside a handler, `push(...)` promises and sends an extra response the client didn't ask for
(enable it client-side with `maxPushId >= 0` on `withHttp3Connection`, and collect `connection.pushes`):

```kotlin
onRequest = {
    response.send(200, body = indexHtml)
    push(path = "/style.css") {
        send(200, body = css) // `this` is the pushed Http3ServerResponse
    }
}
```

## Next Steps

- [WebTransport](./webtransport) — bidirectional sessions, streams, and datagrams over HTTP/3
- [QUIC Overview](../quic/intro) — the transport HTTP/3 is built on
