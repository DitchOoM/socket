---
sidebar_position: 2
title: Getting Started
---

# Getting Started

## Installation

Add the socket dependency to your `build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.ditchoom:socket:<latest-version>")
    // Optional: streaming transforms (mapBuffer, asStringFlow, lines)
    implementation("com.ditchoom:buffer-flow:<latest-version>")
    // Optional: compression
    implementation("com.ditchoom:buffer-compression:<latest-version>")
}
```

Find the latest versions on [Maven Central](https://central.sonatype.com/search?q=com.ditchoom).

## Requirements

- **JDK 25** for building (configured via Gradle toolchain); the published JVM artifacts run on JDK 17+
- **Kotlin 2.0+** (Kotlin Multiplatform)
- **macOS** required for building Apple targets

## Your First Connection

### Request/Response

Connect, send a request, read the response, close:

```kotlin
val socket = ClientSocket.connect("example.com", 80).orReturn { return it }
socket.writeString("GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n")
val response = socket.readString()
socket.close()
```

### Lambda-Scoped Connections

For automatic resource cleanup, use the lambda variant:

```kotlin
val response = ClientSocket.connect("example.com", 80) {
    writeString("GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n")
    readString()
}.orReturn { return it } // socket closed automatically
```

## Streaming

For connections that stay open and emit data continuously, use `readFlowLines()`:

```kotlin
ClientSocket.connect("broker.example.com", 8883, TransportConfig.Default.withTls(TlsConfig.Default)) {
    writeString("SUBSCRIBE events\n")
    readFlowLines().collect { line ->
        println(line)
    }
}.orReturn { return it }
```

Or return a cold Flow — the socket opens when collection starts:

```kotlin
fun streamEvents(host: String): Flow<String> = flow {
    ClientSocket.connect(host, 8883, TransportConfig.Default.withTls(TlsConfig.Default)) {
        writeString("SUBSCRIBE events\n")
        emitAll(readFlowLines())
    }.orReturn { throw IOException("no connection: $it") }
}

// Compose with Flow operators
streamEvents("broker.example.com")
    .filter { "critical" in it }
    .take(100) // auto-closes socket after 100 lines
    .collect { alert(it) }
```

## Echo Server

```kotlin
ServerSocket.bind(7000) {                  // this: BoundServer; unbound when the block returns
    serve {                                // this: ClientSocket, one per accepted connection
        writeString(readString())          // echo back
    }                                      // a handler that throws ends only its own connection
}.orReturn { return it }                   // NotBound(port, why)

// Long-lived: port 0 takes an ephemeral port
val server = ServerSocket.bind(0).orReturn { return it }
val client = ClientSocket.connect("localhost", server.port).orReturn { return it }
client.writeString("Hello!")
val echo = client.readString() // "Hello!"
client.close()
server.close()
```

## Next Steps

- [Client Socket](./core-concepts/client-socket) — Detailed client API with streaming patterns
- [Server Socket](./core-concepts/server-socket) — Server bind and accept
- [TLS](./core-concepts/tls) — Encrypted connections
- [Socket Options](./core-concepts/socket-options) — TCP tuning
- [Recipe: Building a Protocol Client](./guides/building-a-protocol) — Full-stack example
