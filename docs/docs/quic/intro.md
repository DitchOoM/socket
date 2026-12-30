---
sidebar_position: 1
title: QUIC Overview
---

# QUIC

`quic-quiche` is a sister artifact (the engine; the `quic` contract it implements comes with it) that adds a QUIC (RFC 9000) client and server with the same
suspend-based shape as the `tcp` module, and the same buffer
discipline. It lives in a separate dependency so TCP-only consumers don't pay for it.

```kotlin skip="Gradle build script"
dependencies {
    implementation("com.ditchoom:quic-quiche:<latest-version>")
}
```

### On a JVM, add the host's library

On a desktop or server JVM, the native library is an artifact of its own, one per host, so an app ships only
the hosts it runs on. Android, Linux native and Apple need nothing more: their artifacts carry it.

| Host | Artifact |
|------|----------|
| Linux x64 | `com.ditchoom:quic-quiche-natives-linux-x64` |
| Linux arm64 | `com.ditchoom:quic-quiche-natives-linux-arm64` |
| macOS on Apple silicon | `com.ditchoom:quic-quiche-natives-macos-arm64` |
| macOS on Intel | `com.ditchoom:quic-quiche-natives-macos-x64` |
| Windows x64 | `com.ditchoom:quic-quiche-natives-windows-x64` |
| All of them | `com.ditchoom:quic-quiche-natives-all` |

```kotlin skip="Gradle build script"
dependencies {
    implementation("com.ditchoom:quic-quiche:<latest-version>")
    runtimeOnly("com.ditchoom:quic-quiche-natives-linux-x64:<latest-version>")   // the server
    runtimeOnly("com.ditchoom:quic-quiche-natives-macos-arm64:<latest-version>") // a developer's Mac
}
```

Keep them at `quic-quiche`'s version; `platform("com.ditchoom:socket-bom:<latest-version>")` does it for you. In a
multiplatform build they go in `jvmMain`. Without the host's, every connect and serve is refused with
`QuicRefusal.Platform.NativesMissing`, which names the artifact to add.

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
| JVM / Android | [quiche](https://github.com/cloudflare/quiche) | FFM on JDK 21+, JNI on JDK ≤20. A JVM needs its [host's library](#on-a-jvm-add-the-hosts-library) |
| Linux (x64/arm64) | quiche cinterop | Static `libquiche.a`, UDP on an epoll loop (no io_uring needed) |
| Apple (iOS/macOS) | quiche cinterop | Client UDP over `NWConnection` (path-migration aware), server on a dual-stack POSIX UDP socket |
| tvOS / watchOS | — | Every connect and bind answers `QuicRejected(QuicRefusal.Platform.NoQuic)` (no quiche build) |
| JS / wasmJs | — | Every connect and bind answers `QuicRejected(QuicRefusal.Platform.NoQuic)` (no raw UDP) |

## The Shape of the API

`connectQuic(host, port, alpn)` answers an `Outcome`: the connection, or a typed reason there is none.
The block form, whose receiver is the connection, owns the connection's lifetime: the handshake completes before your block runs, and the connection
closes when the block exits — on normal return, exception, or cancellation.

```kotlin
connectQuic(Quiche, Dial("example.com", 443), Alpn("myproto")) {
    // open streams, send datagrams…
    openStream {
        // …
    }
} // connection closed here
```

The `Alpn` is the one required argument: QUIC always negotiates an application protocol during the TLS handshake.
`QuicClientOptions.Default` and `QuicServerOptions.Default` with their `with…` functions tune the rest; what both have is `QuicOptions`.

## Who closes what

The **connection block is the resource boundary.** When the block exits, the connection — and every
stream opened on it — is torn down, so a stream you forget to finish is reclaimed, not leaked. You
still call `send.closeWrite()` to send the peer a prompt FIN, and to release streams as you finish them
in a **long-lived** connection that opens many.

**Buffers are the exception** if you allocate them yourself: the connection does not own them. Prefer `write { }`, which builds
the bytes in the stream's own memory, so there is nothing to free. When you do allocate, allocate from the connection's own
`bufferFactory` rather than a global, so your buffers match the connection's allocation strategy, and free the buffer in a
`finally`:

```kotlin
connectQuic(Quiche, Dial("example.com", 443), Alpn("myproto")) {
    val connection = this
    openStream {
        // Build in place: the library frees it.
        write { writeText("hello quic!") }

        // Or send a buffer you own: the stream only borrows it, so you free it.
        val out = connection.bufferFactory.allocate(5.bytes)
        try {
            out.writeText("again")
            out.resetForRead()
            send.write(out, SendEnd.Finish)
        } finally {
            out.freeNativeMemory()
        }
    }
}
```

`bufferFactory` defaults to [`BufferPool.io`](./connection#buffers-bufferpoolio) —
the native-memory factory QUIC needs — unless you override `TransportConfig.bufferFactory`.

## Next Steps

- [Connections & Streams](./connection) — client, server, the stream lifecycle, and datagrams
- [Trace Capture & Retrace](./trace-capture) — record a connection's packet-level trace and deobfuscate it
- [HTTP/3 & WebTransport](../http3/intro) — the `http3` layer built on top of QUIC
