---
sidebar_position: 2
title: Getting Started
---

# Getting Started

## Installation

Add the TCP module to your `build.gradle.kts`. It brings the shared contracts (`transport`, `io`, `outcome`) and the buffer library:

```kotlin skip="Gradle build script"
dependencies {
    implementation("com.ditchoom:tcp:<latest-version>")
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

Connect, write a request, read the response, close. Every call answers an `Outcome`: the value, or why there is none.

```kotlin
val reply: Outcome<String> =
    connectTcp(Dial("example.com", 80)) {      // this: TcpConnection, closed when the block ends
        write { writeText("GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n") }
            .fold({ read { readString() } }, { Outcome.failed(it) })
    }.orReturn { return Outcome.failed(it) }       // why there is no connection
reply.fold({ text -> println(text) }, { why -> println("the exchange ended: $why") })
```

The failure of `connect` is only the dial's. What the block returns is its own value, here the `Outcome` of the read.

## Streaming

For connections that stay open and emit data continuously, use `readEach`. It reads again and again until the connection ends, and answers how it ended:

```kotlin
val config = TransportConfig.Default.withTls(TlsConfig.Default)
val ended: Failure =
    connectTcp(Dial("broker.example.com", 8883), config) {
        write { writeText("SUBSCRIBE events\n") }
            .fold({ readEach { println(readString()) } }, { it })
    }.orReturn { return Outcome.failed(it) }
println("the stream ended: $ended")
```

A read gives you the bytes that have arrived, which need not be a whole line. For messages with a boundary, pass a decoder: `readEach(decoder) { message -> ... }`.

Or return a cold Flow. The socket opens when collection starts:

```kotlin
fun streamEvents(host: String): Flow<String> =
    flow {
        val config = TransportConfig.Default.withTls(TlsConfig.Default)
        connectTcp(Dial(host, 8883), config) {
            write { writeText("SUBSCRIBE events\n") }
                .fold({ readEach { emit(readString()) } }, { it })
        }.orReturn { error("no connection: $it") }
    }
```

```kotlin
// Compose with Flow operators
streamEvents("broker.example.com")
    .filter { "critical" in it }
    .take(100) // cancels the collection, and so closes the socket, after 100 events
    .collect { println(it) }
```

## Echo Server

```kotlin
bindTcp(BindTo.anyAddress(Port(7000))) {                  // this: TcpListener; unbound when the block returns
    serve {                                // this: TcpConnection, one per accepted connection
        readEach { write(this) }           // echo each read back, in place
    }                                      // a handler that throws ends only its own connection
}.orReturn { return Outcome.failed(it) }   // NotBound(port, why)
```

## Next Steps

- [TCP Connection](./core-concepts/tcp-connection) — Detailed client API with streaming patterns
- [TCP Listener](./core-concepts/tcp-listener) — Server bind and accept
- [TLS](./core-concepts/tls) — Encrypted connections
- [Socket Options](./core-concepts/socket-options) — TCP tuning
- [Memory: who owns a buffer](./core-concepts/memory-ownership) — which calls free a buffer for you and which leave it to you
- [Recipe: Building a Protocol Client](./guides/building-a-protocol) — Full-stack example
