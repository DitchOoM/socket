---
sidebar_position: 3
title: TLS/SSL
---

# TLS/SSL

Socket supports TLS/SSL encrypted connections on all platforms. TLS is enabled by `TransportConfig.withTls(TlsConfig)` on the config a connect takes.

## Client TLS

```kotlin
val config = TransportConfig.Default.withTls(TlsConfig.Default)
val response: Outcome<String> =
    connectTcp(Dial("example.com", 443), config) {
        write { writeText("GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n") }
            .fold({ read { readString() } }, { Outcome.failed(it) })
    }.orReturn { return Outcome.failed(it) }  // Unreachable, Untrusted or NoCommonProtocol
```

The socket closes when the block returns, throws or is cancelled.

## Platform Implementations

| Platform | TLS Implementation |
|----------|-------------------|
| JVM/Android | `SSLEngine` wrapping NIO sockets |
| Apple | Network.framework (native TLS in `NWConnection`) |
| Linux Native | OpenSSL 3.0 (statically linked for glibc compatibility) |
| Node.js | Node.js `tls` module |

## Streaming over TLS

TLS is a transparent layer: all streaming patterns work identically over encrypted connections:

```kotlin
val config = TransportConfig.Default.withTls(TlsConfig.Default)
val ended: Failure =
    connectTcp(Dial("broker.example.com", 8883), config) {
        write { writeText("SUBSCRIBE events\n") }
            .fold({ readEach { println(readString()) } }, { it })
    }.orReturn { return Outcome.failed(it) }
```

To decompress what arrives, copy each read out of its block and pass it to `decompress` from `buffer-compression`; see
[TCP Connection](./tcp-connection#compression).

## Opening on an owner

The TLS settings are part of the config you open with. A graceful end sends `close_notify` first; an immediate end, or a handler that throws under `OnThrow.Cut`, resets the connection and sends none:

```kotlin
connectionScope(TransportConfig.Default.withTls(TlsConfig.Default)) {
    val socket = connectTcp(Dial("example.com", 443)).orReturn { return@connectionScope Outcome.failed(it) }
    // ... use socket ...
}
```
