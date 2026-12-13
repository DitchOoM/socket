---
sidebar_position: 2
title: WebTransport
---

# WebTransport

WebTransport (RFC 9220 + draft-ietf-webtrans-http3) runs bidirectional sessions over an HTTP/3
connection. A session is established with an Extended CONNECT and then multiplexes its own streams
and datagrams — think of it as a browser-friendly, multiplexed alternative to WebSocket built on
QUIC.

Enable it on both ends by passing `WebTransportOptions`. `maxSessions` is how many peer-initiated
sessions you'll accept:

```kotlin
data class WebTransportOptions(val maxSessions: Long = 1)
```

## Establishing a Session

A session is a scope. The **client** calls `connectWebTransport` with the request and a block; the session is the block's
receiver, and it is closed when the block ends (cleanly after a return). The call answers the block's value, or why no
session was established, in which case the block did not run:

```kotlin
withHttp3Connection(Quiche, "example.com", port, webTransport = WebTransportUse.On()) {
    val connected =
        connectWebTransport(WebTransportRequest(authority = "example.com", path = "/wt")) {
            // this: WebTransportSession
            openStream { send(hello, Codec, SendEnd.Finish); readEach { readInto(out) } }
            datagrams.send(ping)
        }
}
```

The **server** supplies an `onWebTransport` handler that receives each CONNECT as a `WebTransportOffer`. `accept` answers 2xx
and runs a block with the session as its receiver; `reject(status)` refuses:

```kotlin
withHttp3Server(
    Quiche,
    port = 0,
    tlsConfig = QuicTlsConfig("cert.pem", "key.pem"),
    webTransport = WebTransportUse.On(),
    onWebTransport = { offer ->
        if (offer.path == "/wt") {
            offer.accept {
                // this: WebTransportSession
                handleStreams { /* this: WebTransportIncomingStream */ }
            }
        } else {
            offer.reject(404)
        }
    },
    onRequest = { response.send(404) }, // non-WebTransport requests
) {
    awaitCancellation()
}
```

## Serving Browsers Without a CA

A browser can reach a server with no DNS name and no CA-issued certificate through
`serverCertificateHashes`, provided the certificate is ECDSA P-256 and valid for at most 14 days.
`peerCertificates` mints one; hand its `hash` to the browser over your own signalling channel:

```kotlin
when (val certificates = Quiche.peerCertificates) {
    is PeerCertificateSupport.Available -> certificates.mint().use { certificate ->
        signalling.publish(certificate.hash) // browser: { algorithm: "sha-256", value: <hash bytes> }
        withHttp3Server(
            Quiche,
            certificate = certificate,
            webTransport = WebTransportOptions(maxSessions = 4),
            onWebTransport = { accept() },
            onRequest = { response.send(404) },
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

```kotlin
connectWebTransport(request) {
    openStream {
        send(request, RequestCodec, SendEnd.Finish)       // the stream's header goes in front of this first send
        readEach { readInto(out) }                          // this: Lent, the stream's own bytes
    }
    openSendStream { send(note, NoteCodec, SendEnd.Finish) }
}
```

Reads lend the stream's bytes guarded, as every read here does: they are valid only while the block runs, and a use after it,
a later read's included, throws `LentAfterScope`. `Lent.copy()` keeps what must outlive the block. A decoded message
(`receive(codec) { message -> }`) is the user's own value, so it stays a lambda parameter. A stream answers in WebTransport's own
types (`WebTransportWrite`, `WebTransportRead`), which name the session's end where a QUIC stream names the connection's;
none is an exception.

The peer's streams come to `handleStreams { }`, which runs its handler once for each, on the connection's handler lane, with
the stream as the receiver (`when (this) { is WebTransportStream -> ...; is WebTransportReceiveStream -> ... }`). It answers once
the session has ended and every handler has returned:

```kotlin
handleStreams {
    if (this is WebTransportStream) {
        val text = StringBuilder()
        receive.readEach { text.append(readString()) }
        send("echo:$text", Utf8, SendEnd.Finish)
    }
}
```

To abort a stream, `reset(code)` (send direction) or `stop(code)` (receive direction); the WebTransport application code is
mapped into the HTTP/3 error-code space per draft section 4.3.

## Datagrams

A session sends and receives unreliable datagrams (RFC 9297), provided QUIC datagrams are enabled on the underlying
connection. `datagrams.send(...)` never suspends. How received datagrams reach the application is chosen per session:
`Queued` (the default; copied into a bounded ring, read with `receive` or `receiveEach`) or `Direct` (lent to a receiver on
the connection's reader, with no copy and no suspension). Either way the datagram's bytes are lent guarded: valid only
while the block runs.

```kotlin
connectWebTransport(request) {
    datagrams.send(ping)
    (datagrams as SessionDatagrams.Queued).receiveEach { handle(readInt()) }   // this: Lent
}

// Lent to a receiver, on the connection's reader:
WebTransportRequest(authority, path, datagrams = WebTransportDatagramDelivery.Direct { handle(readInt()) })
```

## Draining and Closing

Two distinct lifecycle signals:

- **Drain** (`drain()`, draft section 5) asks the peer to *stop opening new streams* while keeping the session open so in-flight
  work finishes. The peer observes it with `awaitDrain()`, which also returns if the session ends first.
- **Close** (`close(WebTransportClose)`) ends the session with an application code and reason (WT_CLOSE_SESSION capsule + FIN).
  `awaitEnd()` suspends until the session ends and answers how, as a `WebTransportSessionEnd`.

```kotlin
connectWebTransport(request) {
    drain()                                   // tell the peer to stop opening streams, let in-flight work finish
    close(WebTransportClose.Clean)
}
```

## Next Steps

- [HTTP/3](./intro) — the request/response and server-push layer beneath WebTransport
- [QUIC: Connections & Streams](../quic/connection) — the stream model WebTransport streams inherit
