---
sidebar_position: 2
title: WebTransport
---

# WebTransport

WebTransport (RFC 9220 + draft-ietf-webtrans-http3) runs bidirectional sessions over an HTTP/3
connection. A session is established with an Extended CONNECT and then multiplexes its own streams
and datagrams — think of it as a browser-friendly, multiplexed alternative to WebSocket built on
QUIC.

Enable it on both ends with `WebTransportUse.On()`. `WebTransportLimits.sessions` is how many peer-initiated
sessions you'll accept:

```kotlin
val use = WebTransportUse.On(WebTransportLimits.Default.withSessions(4u))
```

## Establishing a Session

A session is a scope. The **client** calls `connectWebTransport` with the request and a block; the session is the block's
receiver, and it is closed when the block ends (cleanly after a return). The call answers the block's value, or why no
session was established, in which case the block did not run:

```kotlin
import com.ditchoom.http.Authority
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.http.h3.webtransport.WebTransportRequest
import com.ditchoom.http.h3.webtransport.WebTransportUse

connectHttp3(Quiche, Origin.Https("example.com", 443), webTransport = WebTransportUse.On()) {
    val connected =
        connectWebTransport(WebTransportRequest(authority = Authority("example.com"), path = "/wt")) {
            // this: WebTransportSession
            openStream {
                write(Ping(1), PingEncoder, SendEnd.Finish)
                readEach { process(readString()) }
            }
            datagrams.send(Ping(2), PingEncoder)
        }
}
```

The server has 15 seconds in all to answer the CONNECT; past it the call answers `DeadlinePassed`. `WebTransportRequest(..., answerWait = ...)`
takes another wait, `Deadline.UntilClosed` none.

To dial a session from a URL, `connectWebTransport(engine, url)` opens one on an owner, in the same three forms as `connectTcp` and
`connectQuic`. It is in `http3` (it brings up an HTTP/3 connection on the owner and a session on it), and answers the neutral
`WebTransportSession` of the `webtransport` module. The browser dial is `webtransport`'s own, `connectWebTransport(url)`, on the
platform's `WebTransport`:

```kotlin
import com.ditchoom.http.h3.webtransport.connectWebTransport
import com.ditchoom.transport.connectionScope

suspend fun hello() =
    connectionScope {
        // The session, and the HTTP/3 connection under it, belong to this owner and end with it.
        val session = connectWebTransport(Quiche, Url.Https("https://example.com/wt"))
        // The block form ends the session, and its connection, when the block ends.
        connectWebTransport(Quiche, Url.Https("https://example.com/wt")) { close(7u, "done") }
    }
```

The neutral session is the io streams' own shape: `BidiStreams<WebTransportStream>` and `UniStreams<WebTransportSendStream,
WebTransportReceiveStream>`. A stream opens with `open()` (`openUni()`), answering a `StreamOpen`, and the peer's streams come to
`acceptEach { }` (`acceptUniEach { }`), each living as long as its block; none is ever `Arrival.Early`, because a session exists only
after its CONNECT was answered. `closeWrite()` is the FIN, `reset(code)` and `stop(code)` carry a `WebTransportAppErrorCode`, the
`unsigned long` of the browser's `WebTransportError.streamErrorCode`, and a peer's own come back as `End.PeerReset(code)`:

```kotlin given="session: com.ditchoom.webtransport.WebTransportSession"
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.readEach
import com.ditchoom.io.write

when (val opened = session.open()) {
    is StreamOpen.Opened -> {
        val stream = opened.stream
        stream.write { writeText("ping") }
        stream.closeWrite()
        stream.readEach { println(readString()) }
    }
    is StreamOpen.NotOpened -> println("no stream: $opened")
}
```

The **server** supplies an `onWebTransport` handler that receives each CONNECT as a `WebTransportOffer`. `accept` answers 2xx
and runs a block with the session as its receiver; `reject(status)` refuses:

```kotlin
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.sansio.Fields

bindHttp3(
    Quiche,
    tls = QuicTlsConfig.of("cert.pem", "key.pem"),
    at = BindTo.Ephemeral,
    options = Http3ServerOptions.Default.withWebTransport(WebTransportUse.On()),
    onWebTransport = { offer ->
        if (offer.path == "/wt") {
            offer.accept {
                // this: WebTransportSession
                handleStreams { /* this: WebTransportIncomingStream */ }
            }
        } else {
            offer.reject(Status.NotFound)
        }
    },
    onRequest = { respond(ResponseHead(Status.NotFound, HttpVersion.Http3, Fields.Empty)) }, // non-WebTransport requests
) {
    awaitCancellation()
}
```

## Serving Browsers Without a CA

A browser can reach a server with no DNS name and no CA-issued certificate through
`serverCertificateHashes`, provided the certificate is ECDSA P-256 and valid for at most 14 days.
`peerCertificates` mints one; hand its `hash` to the browser over your own signalling channel:

```kotlin given="signalling: Signalling"
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.http.h3.webtransport.WebTransportLimits
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.sansio.Fields

when (val certificates = Quiche.peerCertificates) {
    is PeerCertificateSupport.Available -> certificates.mint().use { certificate ->
        signalling.publish(certificate.hash) // browser: { algorithm: "sha-256", value: <hash bytes> }
        bindHttp3(
            Quiche,
            certificate = certificate,
            at = BindTo.Ephemeral,
            options = Http3ServerOptions.Default.withWebTransport(WebTransportUse.On(WebTransportLimits.Default.withSessions(4u))),
            onWebTransport = { offer -> offer.accept { awaitEnd() } },
            onRequest = { respond(ResponseHead(Status.NotFound, HttpVersion.Http3, Fields.Empty)) },
        ) {
            awaitCancellation()
        }
    }
    PeerCertificateSupport.Unavailable -> Unit // no QUIC server on this platform
}
```

The certificate never renews itself. Mint a successor before `renewAt(lead)` and publish both hashes
while both are valid. `PeerCertificateValidity.of(duration)` picks a shorter lifetime; one longer than 14
days cannot be constructed. The private key stays in memory until `close()`. It reaches the TLS stack only
while the server binds, as owner-only files that are deleted as soon as the bind returns.

## Streams

A session opens streams as raw QUIC does, but scoped to the session, and a stream is the scope of its block, as a QUIC stream
is. `openStream { }` runs its block with a `WebTransportStream` as the receiver: every send and read verb is called on it. When
the block returns, a sending direction still open is finished and a receiving one not read to its end is stopped; when it
throws, both are reset. A unidirectional stream is only its side: `openSendStream { }` gives a `WebTransportSendStream`.

```kotlin given="connection: Http3Connection, request: WebTransportRequest, out: WriteBuffer"
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.webtransport.WebTransportRequest

connection.connectWebTransport(request) {
    openStream {
        write(Ping(1), PingEncoder, SendEnd.Finish)   // the stream's header goes in front of this first write
        readEach { readInto(out) }                    // this: Lent, the stream's own bytes
    }
    openSendStream { write(Ping(2), PingEncoder, SendEnd.Finish) }
}
```

Reads lend the stream's bytes guarded, as every read here does: they are valid only while the block runs, and a use after it,
a later read's included, throws `LentAfterScope`. `Lent.copy()` keeps what must outlive the block. A decoded message
(`read(decoder, framing, maxFrameBytes) { message -> }`) is the user's own value, so it stays a lambda parameter. A stream answers in WebTransport's own
types (`WebTransportWrite`, `WebTransportRead`), which name the session's end where a QUIC stream names the connection's;
none is an exception.

The peer's streams come to `handleStreams { }`, which runs its handler once for each, on the connection's handler lane, with
the stream as the receiver (`when (this) { is WebTransportStream -> ...; is WebTransportReceiveStream -> ... }`). It answers once
the session has ended and every handler has returned:

```kotlin given="session: WebTransportSession"
import com.ditchoom.http.h3.webtransport.WebTransportSession
import com.ditchoom.http.h3.webtransport.WebTransportStream
import com.ditchoom.http.h3.webtransport.readEach

session.handleStreams {
    if (this is WebTransportStream) {
        val text = StringBuilder()
        receive.readEach { text.append(readString()) }
        val reply = "echo:$text".toReadBuffer()
        try {
            write(reply, SendEnd.Finish)
        } finally {
            reply.freeIfNeeded()
        }
    }
}
```

To abort a stream, `reset(code)` (send direction) or `stop(code)` (receive direction); the WebTransport application code is
mapped into the HTTP/3 error-code space per draft section 4.3.

## Datagrams

A session sends and receives unreliable datagrams (RFC 9297), provided QUIC datagrams are enabled on the underlying
connection. A session needs the peer's QUIC `max_datagram_frame_size` above zero (RFC 9221 section 3), its HTTP/3 `SETTINGS_H3_DATAGRAM`
(RFC 9297 section 2.1.1) and a WebTransport setting, and a connection whose peer lacks one refuses the session
(`WebTransportRefusal.PeerLacks`), so a session you hold carries datagrams. Both the HTTP/3 session's and the neutral `WebTransportSession`'s
(`com.ditchoom.webtransport`) `datagrams` is the endpoint itself, a `Datagrams.OnePeer` like a QUIC connection's `Negotiated.datagrams`
and a UDP socket's; a session has no `NotNegotiated` case to read, because it cannot exist without datagrams. On the endpoint, `send(...)` never
suspends and answers `DatagramSend.Sent` or `DatagramSend.Dropped` (`Full`, `TooBig`, `Closed`), and `datagrams.close()` ends the
datagram flow only (the session and its streams go on). How received datagrams reach the application is chosen per session:
`Queued` (the default; copied into a bounded ring, read with `receive` or `receiveEach`) or `Direct` (lent to a receiver on
the connection's reader, with no copy and no suspension). Either way the datagram's bytes are lent guarded: valid only
while the block runs.

```kotlin given="connection: Http3Connection, request: WebTransportRequest"
import com.ditchoom.http.Authority
import com.ditchoom.http.h3.webtransport.SessionDatagrams
import com.ditchoom.http.h3.webtransport.WebTransportDatagramDelivery
import com.ditchoom.http.h3.webtransport.WebTransportDatagramReceiver
import com.ditchoom.http.h3.webtransport.WebTransportRequest
import com.ditchoom.io.datagram.receiveEach

connection.connectWebTransport(request) {
    datagrams.send(Ping(1), PingEncoder)
    (datagrams as SessionDatagrams.Queued).receiveEach { println(it.payload.readInt()) }   // it: ReceivedDatagram
}

// Lent to a receiver, on the connection's reader:
val direct = WebTransportRequest(Authority("example.com"), "/wt", datagrams = WebTransportDatagramDelivery.Direct(WebTransportDatagramReceiver { println(readInt()) }))
```

## Draining and Closing

Two distinct lifecycle signals:

- **Drain** (`drain()`, draft section 5) asks the peer to *stop opening new streams* while keeping the session open so in-flight
  work finishes. The peer observes it with `awaitDrain()`, which also returns if the session ends first.
- **Close** (`close(WebTransportClose)`) ends the session with an application code and reason (WT_CLOSE_SESSION capsule + FIN).
  `awaitEnd()` suspends until the session ends and answers how, as a `WebTransportSessionEnd`.

```kotlin given="connection: Http3Connection, request: WebTransportRequest"
import com.ditchoom.http.h3.webtransport.WebTransportClose

connection.connectWebTransport(request) {
    drain()                                   // tell the peer to stop opening streams, let in-flight work finish
    close(WebTransportClose.Clean)
}
```

### Sessions belong to their connection

A session is owned by the HTTP/3 connection it runs on. When that connection ends gracefully (its owner's shutdown, `close(Shutdown.Graceful())`,
or a server's `stopAccepting()`), every session on it is asked to wind down with `WT_DRAIN_SESSION` and the connection takes no new
session. The sessions go on until the app ends them, within the limit; the end waits for them. A session still open at the limit, or
cut by an immediate end, is listed in the `ShutdownReport` as a `WebTransportUnfinished`: the sessions (by their CONNECT stream) with
the streams that still owed the peer bytes, and the datagrams that never left. A connection whose sessions all ended is not listed.

## Next Steps

- [HTTP/3](./intro) — the request/response layer beneath WebTransport
- [QUIC: Connections & Streams](../quic/connection) — the stream model WebTransport streams inherit
