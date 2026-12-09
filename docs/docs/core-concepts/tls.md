---
sidebar_position: 3
title: TLS/SSL
---

# TLS/SSL

Socket supports TLS/SSL encrypted connections on all platforms. TLS is enabled by `TransportConfig.withTls(TlsConfig)` on the config a connect takes.

## Client TLS

```kotlin
val socket = ClientSocket.connect("example.com", 443, TransportConfig.Default.withTls(TlsConfig.Default)).orReturn { return it }
socket.writeString("GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n")
val response = socket.readString()
socket.close()
```

## Platform Implementations

| Platform | TLS Implementation |
|----------|-------------------|
| JVM/Android | `SSLEngine` wrapping NIO sockets |
| Apple | Network.framework (native TLS in `NWConnection`) |
| Linux Native | OpenSSL 3.0 (statically linked for glibc compatibility) |
| Node.js | Node.js `tls` module |

## Lambda Variant

```kotlin
val response = ClientSocket.connect("example.com", 443, TransportConfig.Default.withTls(TlsConfig.Default)) {
    writeString("GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n")
    readString()
}.orReturn { return it }
```

## Streaming over TLS

TLS is a transparent layer — all streaming patterns work identically over encrypted connections:

```kotlin
ClientSocket.connect("broker.example.com", 8883, TransportConfig.Default.withTls(TlsConfig.Default)) {
    writeString("SUBSCRIBE events\n")
    readFlowLines().collect { line ->
        println(line)
    }
}.orReturn { return it }
```

Streaming with decompression over TLS:

```kotlin
ClientSocket.connect("data.example.com", 443, TransportConfig.Default.withTls(TlsConfig.Default)) {
    readFlow()
        .mapBuffer { decompress(it, Gzip).getOrThrow() }
        .asStringFlow()
        .lines()
        .collect { line -> process(line) }
}.orReturn { return it }
```

## SocketConnection with TLS

For protocol implementations that need a buffer pool and stream processor with TLS:

```kotlin
SocketConnection.connect(
    hostname = "example.com",
    port = 443,
    options = ConnectionOptions(
        config = TransportConfig.Default.withTls(TlsConfig.Default),
    ),
) { conn ->
    // conn.pool, conn.stream, and conn.socket are all available
}
```

## Manual Allocation

```kotlin
val socket = ClientSocket.allocate()
socket.open(port = 443, hostname = "example.com", config = TransportConfig.Default.withTls(TlsConfig.Default))
// ... use socket ...
socket.close()
```
