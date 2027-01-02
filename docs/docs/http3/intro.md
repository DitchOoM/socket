---
sidebar_position: 1
title: HTTP/3
---

# HTTP/3

`http3` implements HTTP/3 (RFC 9114) — including QPACK header compression (RFC 9204), and the WebTransport extension (RFC 9220) — on top of `quic`. It's a separate
artifact:

```kotlin skip="Gradle build script"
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

`connectHttp3` (on an owner, `ConnectionScope.connectHttp3`, or with an owner of its own for the block, as here) performs the QUIC handshake with the `h3` ALPN, bootstraps the HTTP/3 control
and QPACK streams, and hands you an `Http3Connection`:

```kotlin
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.request
import com.ditchoom.http.h3.client.connectHttp3

val (status, text) = connectHttp3(Quiche, Origin.Https("example.com", 443)) {
    request(Http3Request(method = Method.Get, authority = Authority("example.com"), path = RequestTarget.Root)) {
        // `this` is the response, released when the block ends: nothing to close
        val text = StringBuilder()
        body.readEach { text.append(readString()) } // `body` is a ByteIn: every read verb works on it
        status to text.toString()
    }
}.orReturn { return Outcome.failed(it) }   // QuicRejected, Untrusted, NoCommonProtocol, NotOpened
```

For large or streamed responses, read the DATA frames as they arrive with `body.readEach { readInto(out) }` (the bytes are lent, so
the end is `End.PeerFinished` and a use after the block throws `LentAfterScope`) instead of collecting the body whole. To keep it whole, `response.body.retainAll(1.MiB)` answers the pieces as `KeptBytes` you close (`use { }`), fails with `End.Overrun` once the body passes the limit you state, and joins nothing: `kept.contiguous()` is the one copy, for a library that needs one buffer. To read it whole without keeping it, `response.body.readAll(1.MiB) { all -> }` holds every chunk for the block and releases them when it ends. The block-less
`connection.request(request)` answers the response itself; close it. The response's `status` is a `Status`, its `headers` are
`Fields`, and `response.trailers()` is the sealed `Trailers`: `NotReached` until the body has been read to its end, then `None` or
`Received(fields)`. Method, authority, path and scheme of a request are the same `Method`, `Authority`, `RequestTarget` and `Scheme`
types HTTP/1.1 and HTTP/2 use.

### Streaming a request body

To send a body incrementally instead of buffering it, use the lambda form — it hands you an
`Http3RequestBody` you write DATA frames into:

```kotlin given="connection: Http3Connection, part1: ReadBuffer, part2: ReadBuffer"
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h3.client.Http3Connection

val response = connection.request(
    method = Method.Post,
    authority = Authority("example.com"),
    path = RequestTarget("/upload"),
) {
    // `this` is an Http3RequestBody — each write() sends one DATA frame, in order.
    // A write only borrows its buffer until it returns: you still own `part1` and `part2` and free them.
    write(part1)
    write(part2)
}
response.close() // the response's reader holds buffers until you close it
```

## Server

`bindHttp3` binds a QUIC server, and its `serve { }` runs your handler for each request, on the config's workers. The handler
receives an `Http3ServerExchange` (the shared `ServerExchange` every HTTP version's server hands out, plus this request's `scheme`; the host it is for is `request.authority`) and
returns the `Responded` its answer gave. Only `respond` and `reset` create one, so a handler that answers nothing does not compile, and there is no implicit `500`:

```kotlin given="identity: TlsIdentity"
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields

val contentTypeTextPlain = FieldList(BufferFactory.managed()).apply { add(FieldName("content-type"), "text/plain") }
val ok = ResponseHead(Status.Ok, HttpVersion.Http3, contentTypeTextPlain)
val notFound = ResponseHead(Status.NotFound, HttpVersion.Http3, Fields.Empty)

bindHttp3(Quiche, BindTo.Ephemeral, QuicTlsConfig.of(identity)) { // any free port; read it back from `port`
    serve { // until this block is cancelled
        when (request.head.target.text) {
            "/hello" -> {
                // `respond` writes the body but doesn't take ownership: free it in `finally`.
                // QUIC buffers must be native memory; `BufferPool.io` guarantees that.
                val body = BufferPool.io.allocate(64.bytes)
                try {
                    body.writeText("hello from h3")
                    body.resetForRead()
                    respond(ok, body)
                } finally {
                    body.freeNativeMemory()
                }
            }
            else -> respond(notFound)
        }
    }
}
```

### 0-RTT: which requests run early

A server takes no 0-RTT unless its bind says which early requests run at once. They can be a replay of a captured first flight, so
`EarlyRequests.SafeMethods` lets GET, HEAD and OPTIONS run, and every other request waits for the handshake and then runs as usual:

```kotlin given="identity: TlsIdentity"
import com.ditchoom.http.Status
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.http.server.EarlyRequests

bindHttp3(Quiche, BindTo.Ephemeral, QuicTlsConfig.of(identity), EarlyRequests.SafeMethods) {
    serve { respond(Status.NoContent) }
}
```

`EarlyRequests.of { head -> … }` answers `EarlyAnswer.RunNow` or `EarlyAnswer.Wait` for each request instead.

### Going away: GOAWAY twice, requests finish

A server that is ending says so the way RFC 9114 §5.2 asks. `stopAccepting()` of the `Http3Listener` (or the end of its owner, graceful) sends
each connection a GOAWAY that names the largest possible stream id, which refuses nothing; one round trip later, read on the config's
clock, a second GOAWAY that names the first request the server did not see. A request at or past that id is refused with
`H3_REQUEST_REJECTED`, unprocessed, so the client can send it again elsewhere; the requests below it run to
their end. A graceful `shutdown(Shutdown.Graceful(limit))` of the owner then waits for them and closes the connection, and what did not
finish by the limit comes back in the report as `HttpUnfinished` (each request `NotSent` or `SentNoAck`), beside the connection's own
`QuicUnfinished`:

```kotlin given="owner: ConnectionScope"
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport

val report = owner.shutdown(Shutdown.Graceful(30.seconds))
if (report is ShutdownReport.Incomplete) report.unfinished.forEach { println(it) }
```

A close that left nothing says `Clean`: `Clean.Confirmed` for an HTTP/3 connection whose every request got its answer and whose QUIC streams were all acknowledged, and for the listener;
`Clean.HandedOver(n)` is what a WebTransport session on it says (the bytes of its streams are counted by the connection's own report). The table of what a normal close says, for each
transport and platform, is in [error handling](../core-concepts/error-handling.md#what-a-close-reports).

On the client, `Http3Connection.close(how)` does the same for one connection: a graceful close takes no new request and waits for the
ones in flight (close every `Http3Response`: an open one keeps its request in flight). A request body that is cancelled half way
resets the request with `H3_REQUEST_CANCELLED`, and one that throws with `H3_INTERNAL_ERROR`, so the server never reads a cut upload
as a whole one.

`respond(head, content)` is the buffered answer (head + body + the end of the response), and `respond(head)` answers with a head only. For a streamed
response, `respond(head) { write { … } }` writes the content under QUIC's flow control and the block's return ends the response; `closeWrite(trailers)`
ends it with trailers. `reset(code)` answers with a stream reset instead, taking a `QuicAppErrorCode` (for example
`QuicAppErrorCode(Http3ErrorCode.REQUEST_REJECTED)`, which tells the client the request was not processed). A QUIC stream or connection that ended under
the answer is `Responded.NotSent` or `Responded.SentNoAck`, not an exception. Read a request body with `request.body`, a `ByteIn`: `request.body.readEach { readInto(out) }`, or kept whole with
`request.body.retainAll(1.MiB)` (close the `KeptBytes`), or read whole in place with `request.body.readAll(1.MiB) { all -> ... }`.

### Server push

HTTP/3 server push (RFC 9114 §4.6) is not supported, on the client or the server: browsers do not accept it, and HTTP/2 here has none either.
A client never sends `MAX_PUSH_ID`, and a server's `PUSH_PROMISE` or push stream ends the connection with `H3_ID_ERROR`. A server accepts a client's
`MAX_PUSH_ID` and ignores its value (one that goes down is still `H3_ID_ERROR`, §7.2.7), and answers a `CANCEL_PUSH` with `H3_ID_ERROR`, since it promised no push.

## Next Steps

- [WebTransport](./webtransport) — bidirectional sessions, streams, and datagrams over HTTP/3
- [QUIC Overview](../quic/intro) — the transport HTTP/3 is built on
