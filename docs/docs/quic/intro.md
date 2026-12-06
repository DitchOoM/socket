---
sidebar_position: 1
title: QUIC Overview
---

# QUIC

`socket-quic` is a sister artifact that adds a QUIC (RFC 9000) client and server with the same
suspend-based shape as the core `socket` module — and the same zero-copy buffer
discipline. It lives in a separate dependency so TCP-only consumers don't pay for it.

```kotlin
dependencies {
    implementation("com.ditchoom:socket-quic-default:<latest-version>")
}
```

Find the latest version on [Maven Central](https://central.sonatype.com/search?q=com.ditchoom).

## Why QUIC?

- **Multiplexed streams** — many independent bidirectional/unidirectional streams over one
  connection, with no head-of-line blocking between them.
- **Always encrypted** — TLS 1.3 is built into the handshake; there is no plaintext QUIC.
- **Unreliable datagrams** (RFC 9221) — fire-and-forget messages alongside reliable streams.
- **Connection migration** (RFC 9000 §9) — survive a local address change without a new handshake.
- **Same API everywhere** — one Kotlin codebase across JVM, Android, Linux native, and Apple.

## Platform Support

| Platform | Backend | Notes |
|----------|---------|-------|
| JVM / Android | [quiche](https://github.com/cloudflare/quiche) | FFM on JDK 21+, JNI on JDK ≤20 |
| Linux (x64/arm64) | quiche cinterop | Static `libquiche.a`, io_uring UDP |
| Apple (iOS/macOS) | quiche cinterop | Client UDP over `NWConnection` (path-migration aware), server on a dual-stack POSIX UDP socket |
| tvOS / watchOS | — | Every connect and serve is refused with `QuicRefusal.Platform.NoQuic` (no quiche build) |
| JS / wasmJs | — | Every connect and serve is refused with `QuicRefusal.Platform.NoQuic` (no raw UDP) |

## The Shape of the API

`connectQuic` answers a `QuicConnect`: the connection, or a typed reason there is none. The block form
owns the connection's lifetime: the handshake completes before your block runs, and the connection
closes when the block exits — on normal return, exception, or cancellation.

```kotlin
connectQuic("example.com", 443, QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3))) { connection ->
    // open streams, send datagrams…
    connection.openStream { stream ->
        // …
    }
} // connection closed here
```

`QuicOptions.applicationProtocols` is the one required field — QUIC always negotiates an application
protocol during the TLS handshake.

## Who closes what

The **connection block is the resource boundary.** When the block exits, the connection — and every
stream opened on it — is torn down, so a stream you forget to finish is reclaimed, not leaked. You
still call `send.finish()` to send the peer a prompt FIN, and to release streams as you finish them
in a **long-lived** connection that opens many.

**Buffers are the exception** — they aren't owned by the connection, so always pair an allocation with
`use { }` (it frees even if the body throws). Allocate from the connection's own `bufferFactory`
rather than a global, so your buffers match the connection's allocation strategy:

```kotlin
connectQuic("example.com", 443, QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3))) { connection ->
    connection.openStream { stream ->
        connection.bufferFactory.allocate(11).use { out ->  // `bufferFactory` is a QuicConnection member
            out.writeString("hello quic!", Charset.UTF8)
            out.resetForRead()
            stream.send.write(out)
        }
    }
}
```

`bufferFactory` defaults to [`BufferFactory.network()`](./connection#buffers-bufferfactorynetwork) —
the native-memory factory QUIC needs — unless you override `TransportConfig.bufferFactory`.

## Next Steps

- [Connections & Streams](./connection) — client, server, the stream lifecycle, and datagrams
- [Trace Capture & Retrace](./trace-capture) — record a connection's packet-level trace and deobfuscate it
- [HTTP/3 & WebTransport](../http3/intro) — the `socket-http3` layer built on top of QUIC
