Socket
==========

See the [project website][docs] for documentation and APIs.

Cross-platform TCP + TLS with streaming, compression, and buffer pooling — same Kotlin code on JVM, Android, iOS, macOS, Linux, and Node.js.

## Why Socket?

| Concern | Without | With socket + buffer |
|---------|---------|---------------------|
| **Platform I/O** | Separate NIO, NWConnection, io_uring, net.Socket (and quiche per-platform for QUIC) | `ClientSocket.connect()` / `connectQuic()` |
| **TLS** | Configure SSLEngine, SecureTransport, OpenSSL, tls separately | `SocketOptions.tlsDefault()` |
| **Buffer management** | Platform-specific ByteBuffer / NSData / Uint8Array | `ReadBuffer` / `WriteBuffer` everywhere via `BufferFactory` |
| **Memory** | Manual pool or GC pressure | `BufferPool` with `withBuffer`, `BufferFactory.deterministic()` for I/O |
| **Stream parsing** | Roll your own accumulator | `StreamProcessor` |
| **Compression** | Platform-specific zlib | `compress()` / `decompress()` on ReadBuffer |
| **Line splitting** | Manual StringBuilder accumulator | `readFlowLines()` |
| **Streaming transforms** | Manual resetForRead + map boilerplate | `mapBuffer()`, `asStringFlow()` |
| **Backpressure** | Manual flow control | Built into Flow |
| **Coroutines** | Wrap callbacks in `suspendCancellableCoroutine` | Native suspend functions |
| **Cleanup** | try-finally everywhere | Lambda-scoped connections |

## Installation

[![Maven Central](https://img.shields.io/maven-central/v/com.ditchoom/socket.svg)](https://central.sonatype.com/artifact/com.ditchoom/socket)

```kotlin
dependencies {
    implementation("com.ditchoom:socket:<latest-version>")
    // Buffer v4 — required (BufferFactory API, deterministic allocation, scatter-gather)
    implementation("com.ditchoom:buffer:4.0.0")
    // Optional: streaming transforms (mapBuffer, asStringFlow, lines)
    implementation("com.ditchoom:buffer-flow:<latest-version>")
    // Optional: compression
    implementation("com.ditchoom:buffer-compression:<latest-version>")
}
```

Find the latest versions on [Maven Central](https://central.sonatype.com/search?q=com.ditchoom).

### Sister module: `socket-quic`

QUIC client and server live in a separate artifact so the core `socket` module stays small for TCP-only consumers. Same buffer discipline, and no outcome of a connect, open, read or write is an exception: each answers a typed result.

```kotlin
dependencies {
    implementation("com.ditchoom:socket-quic-default:<latest-version>")
}

// Client — handshake completes before the block runs; connection closes on block exit.
connectQuic("example.com", 443, QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3))) { connection ->
    connection.openStream { stream ->
        stream.send.write(buf, SendEnd.Finish)          // read in place, never moved; you keep `buf` and free it
        // Scoped read: your block gets the bytes, the buffer is released on every exit path.
        stream.receive.read { it.readString(it.remaining(), Charset.UTF8) }
            .fold({ response -> response }, { noData -> "no response: $noData" })
    }
}.fold({ opened -> /* the block's value */ }, { notConnected -> /* Refused or Failed, typed */ })

// Server — UDP socket bound for the block's lifetime.
serveQuic(QuicTlsConfig(certChainPath, privKeyPath), quicOptions, port = 4433) { listener ->
    listener.handleConnections { connection ->
        connection.handleStreams { incoming ->
            // … echo, etc. …
        }
    }
}
```

Backed by quiche on every platform: JVM/Android (JNI on JDK ≤20, FFM on JDK 21+), quiche cinterop on Linux native, and quiche cinterop on Apple (client UDP rides `NWConnection` for path-migration awareness; the server uses a dual-stack POSIX UDP socket). tvOS, watchOS and JS/wasmJs have no QUIC: every connect and serve is refused with `QuicRefusal.Platform.NoQuic`.

Each `QuicStream` has independent send/receive sides: `send.write()` / `receive.read { … }` for bytes, `send.finish()` to half-close the send side (FIN) for request/response, `send.reset(code)` to abandon it and `receive.stop(code)` to ask the peer to stop sending.

Buffer ownership is asymmetric, and the scoped `read { … }` above exists so you do not have to hold it in your head: **`write` copies out of your buffer and takes no ownership** (you still own and free what you wrote), while **`read` lends you the stream's own buffer for the block** and releases it on every exit path, exception and cancellation included. The read answers a `ScopedRead`: your block's value, or why there was no data (`PeerFinished`, `PeerReset`, `ConnectionEnded`, `DeadlinePassed`). Unreliable datagrams (RFC 9221) are available via `connection.datagrams` when `QuicOptions.datagrams` is `DatagramSupport.Enabled`.

Allocate send buffers from the connection's `bufferFactory` (defaults to `BufferFactory.network()` — the native-memory factory QUIC needs on every backend) and pair them with `use { }`; the connection reclaims streams on exit, but buffers are yours to free. A datagram handed a heap buffer (`BufferFactory.Default` on Linux native, `BufferFactory.managed()` anywhere) is rejected with a typed `QuicNativeMemoryRequiredException` before anything is sent.

#### Trace capture & retrace

A connection can record a **deterministic-replay trace** — every datagram, state transition, error, and path-stats snapshot, one clock, one line each — by setting `QuicOptions.trace` to `Tracing.Captured`. It's opt-in and zero-cost when off (the default). The sink is **typed**: it receives a `TraceEvent`, and `event.toString()` is the canonical `v1` line, so persisting is just an append:

```kotlin
import com.ditchoom.socket.quic.Tracing
import com.ditchoom.socket.quic.trace.QuicTraceCapture
import com.ditchoom.socket.testkit.trace.TraceSink

val out = File("captured.trace").bufferedWriter()
val opts = QuicOptions(
    applicationProtocols = listOf(ApplicationProtocol.H3),
    trace = Tracing.Captured(QuicTraceCapture(sink = TraceSink { event -> synchronized(out) { out.appendLine(event.toString()) } })),
)
connectQuic("example.com", 443, opts) { connection -> /* … every packet is recorded … */ }
```

On a minified release build (R8/ProGuard, Android **or** JVM), the class names in `STATE`/`ERROR` lines are obfuscated — capture uses **qualified** names precisely so they can be mapped back afterward (no keep-rules; keep your `mapping.txt`). The `socket-quic-trace-tools` artifact retraces them offline:

```kotlin
// build.gradle.kts:  repositories { google(); mavenCentral() }
//                    implementation("com.ditchoom:socket-quic-trace-tools:<latest-version>")
import com.ditchoom.socket.quic.trace.tools.TraceDeobfuscator

val readable = TraceDeobfuscator.fromMapping(File("mapping.txt").readText())
    .deobfuscateAll(File("captured.trace").readLines())
```

See the [Trace Capture & Retrace][trace-docs] guide for per-connection server sinks, the connectivity tap, and the full event model.

#### HTTP/3 & WebTransport — `socket-http3`

`socket-http3` builds HTTP/3 (RFC 9114, with QPACK + server push) and WebTransport (RFC 9220) on top of `socket-quic`:

```kotlin
// HTTP/3 client request/response
withHttp3Connection("example.com", 443) {
    val response = request(Http3Request(method = "GET", authority = "example.com", path = "/"))
    val body = response.readFullBody()
    body.freeIfNeeded() // you own the body buffer
    response.close()
}

// WebTransport session with its own multiplexed streams + datagrams
withHttp3Connection("example.com", port, webTransport = WebTransportOptions(maxSessions = 4)) {
    val session = connectWebTransport(authority = "example.com", path = "/wt")
    val stream = session.openBidiStream()
    stream.write(buf); stream.shutdownSend()
    session.close()
}
```

See the [QUIC][quic-docs] and [HTTP/3 & WebTransport][http3-docs] guides for the full API, including server roles, datagrams, and session drain/close.

## Error Handling

All socket errors are thrown as subtypes of the `SocketException` sealed hierarchy — catch broad categories or specific failure modes:

```kotlin
try {
    ClientSocket.connect(443, "example.com", socketOptions = SocketOptions.tlsDefault()) { socket ->
        socket.writeString("hello")
        socket.readString()
    }
} catch (e: SocketClosedException) {
    // Connection lost (reset, broken pipe, EOF)
} catch (e: SocketConnectionException.Refused) {
    // Nothing listening on that port
} catch (e: SocketUnknownHostException) {
    println("Cannot resolve: ${e.hostname}")
} catch (e: SSLSocketException) {
    // TLS certificate or protocol failure
}
```

## Reconnection

`ReconnectionClassifier` decides whether to retry or give up, with exponential backoff:

```kotlin
val classifier = DefaultReconnectionClassifier()
while (scope.isActive) {
    try {
        ClientSocket.connect(port, hostname, socketOptions) { socket ->
            classifier.reset() // connected — reset backoff
            socket.readFlowLines().collect { process(it) }
        }
    } catch (e: SocketException) {
        when (val decision = classifier.classify(e)) {
            is ReconnectDecision.RetryAfter -> delay(decision.delay)
            is ReconnectDecision.GiveUp -> break // TLS failure, DNS failure — won't recover
        }
    }
}
```

Protocol libraries (WebSocket, MQTT) layer domain-specific classifiers on top — see the [docs][docs].

## Quick Example

```kotlin
// Connect, write, read, close — same code on JVM, iOS, Linux, Node.js
val socket = ClientSocket.connect(
    port = 443,
    hostname = "example.com",
    socketOptions = SocketOptions.tlsDefault(),
)
socket.writeString("GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n")
val response = socket.readString()
socket.close()
```

### Injecting a Buffer Allocation Strategy

`ClientSocket` exposes a `bufferFactory` property so you can control how internal read buffers are allocated. By default, I/O paths (TLS, NIO, io_uring) use `BufferFactory.deterministic()` for native memory with explicit cleanup. You can override this before the first read:

```kotlin
val socket = ClientSocket.connect(port = 9000, hostname = "localhost")
// Use managed (heap) buffers instead of native memory
socket.bufferFactory = BufferFactory.managed()
```

For `SocketConnection`, pass the factory via `ConnectionOptions`:

```kotlin
SocketConnection.connect(
    hostname = "broker.example.com",
    port = 8883,
    options = ConnectionOptions(
        bufferFactory = BufferFactory.deterministic(), // default — native memory, explicit cleanup
    ),
) { conn ->
    // ...
}
```

## Real-Time Streaming over TLS

```kotlin
ClientSocket.connect(8883, hostname = "broker.example.com", socketOptions = SocketOptions.tlsDefault()) { socket ->
    socket.writeString("SUBSCRIBE events\n")
    socket.readFlowLines().collect { line ->
        println(line)
    }
} // socket closed automatically
```

## Streaming as a Flow

Return a cold Flow — the socket opens on collection and closes when done:

```kotlin
fun streamEvents(host: String): Flow<String> = flow {
    ClientSocket.connect(8883, hostname = host, socketOptions = SocketOptions.tlsDefault()) { socket ->
        socket.writeString("SUBSCRIBE events\n")
        emitAll(socket.readFlowLines())
    }
}

// Compose with standard Flow operators
streamEvents("broker.example.com")
    .filter { "critical" in it }
    .onEach { alert(it) }
    .launchIn(scope)
```

## Streaming with Compression

```kotlin
socket.readFlow()
    .mapBuffer { decompress(it, Gzip).getOrThrow() }
    .asStringFlow()
    .lines()
    .collect { line -> process(line) }
```

## Scatter-Gather Writes

`writeGathered()` writes multiple buffers in a single call. Platforms may use true scatter-gather I/O under the hood (e.g., `GatheringByteChannel` on JVM NIO, `writev` on Linux):

```kotlin
val header = BufferFactory.Default.allocate(4)
header.writeInt(payload.remaining())
header.resetForRead()

socket.writeGathered(listOf(header, payload))
```

## Buffer Pooling with SocketConnection

For protocol implementations that exchange many messages, `SocketConnection` bundles a socket with a reusable `BufferPool` — no per-message allocations:

```kotlin
SocketConnection.connect(
    hostname = "broker.example.com",
    port = 8883,
    options = ConnectionOptions(
        socketOptions = SocketOptions.tlsDefault(),
        maxPoolSize = 64,
    ),
) { conn ->
    sensorReadings.collect { reading ->
        conn.withBuffer { buf ->
            val payload = reading.toJson().toReadBuffer()
            val compressed = compress(payload, CompressionAlgorithm.Gzip).getOrThrow()
            buf.writeInt(compressed.remaining())
            buf.write(compressed)
            buf.resetForRead()
            conn.write(buf)
        }
    }
}
```

## Server Example

```kotlin
val server = ServerSocket.allocate()
val clients = server.bind()

launch {
    clients.collect { client ->
        val message = client.readString()
        client.writeString(message) // echo
        client.close()
    }
}

// Connect a client
val client = ClientSocket.connect(server.port())
client.writeString("Hello!")
val echo = client.readString() // "Hello!"
client.close()
server.close()
```

## Part of the DitchOoM Stack

Socket builds on the [buffer v4](https://github.com/DitchOoM/buffer) library for zero-copy memory management. Buffer v4 introduces the `BufferFactory` API (replacing the old `AllocationZone` enum), `BufferFactory.deterministic()` for native memory with explicit cleanup, and `ScopedBuffer` for FFI/JNI-friendly allocation:

```
┌──────────────────────────────────┐
│  Your Protocol (MQTT, WS, ...)   │
├──────────────────────────────────┤
│  socket (TCP + TLS)              │  ← com.ditchoom:socket
├──────────────────────────────────┤
│  buffer-compression (optional)   │  ← com.ditchoom:buffer-compression
├──────────────────────────────────┤
│  buffer-flow                     │  ← com.ditchoom:buffer-flow
├──────────────────────────────────┤
│  buffer v4                       │  ← com.ditchoom:buffer:4.0.0
└──────────────────────────────────┘
```

**Buffer allocation strategies used by socket internally:**

| Path | Factory | Why |
|------|---------|-----|
| TLS handshake/unwrap (JVM) | `BufferFactory.deterministic()` | SSLEngine needs direct ByteBuffers with explicit cleanup |
| NIO read buffers (JVM) | `BufferFactory.deterministic()` | Channel reads require native memory |
| io_uring I/O (Linux) | `BufferFactory.deterministic()` | Kernel requires stable native addresses |
| General-purpose | `BufferFactory.Default` | Platform-optimal allocation, GC-managed |

## Platform Support

**TCP + TLS** (core `socket` module):

| Platform | Implementation |
|----------|---------------|
| JVM 1.8+ | Linux, macOS, Windows: non-blocking `SocketChannel` on the library's own selector loops; other OSes: `AsynchronousSocketChannel` (NIO2). `-Dsocket.jvm.tcp=nio2` or `loop` overrides |
| Android | Non-blocking `SocketChannel` on the library's own selector loops; `-Dsocket.jvm.tcp=nio2` selects `AsynchronousSocketChannel` (NIO2, API 26+) |
| iOS/macOS/tvOS/watchOS | `NWConnection` (Network.framework) |
| Linux (x64/arm64) | `io_uring` (kernel 5.1+, static OpenSSL) |
| Node.js | `net.Socket` |
| Browser | Not supported (throws `UnsupportedOperationException`) |

**QUIC / HTTP&#8203;/3 / WebTransport** (`socket-quic` and friends) — Cloudflare quiche on *every*
platform, Apple included. There is no Network.framework-native QUIC backend:

| Platform | Implementation |
|----------|---------------|
| JVM / Android | quiche via FFM (JDK 21+) or JNI (JDK ≤20) |
| Linux (x64/arm64) | quiche cinterop, static `libquiche.a`, io_uring UDP |
| iOS/macOS | quiche cinterop; client UDP over `NWConnection` (path-migration aware), server on a dual-stack POSIX UDP socket |
| tvOS/watchOS | Not supported (no quiche build) |
| JS / wasmJs | Not supported (no raw UDP) |

## License

    Copyright 2022 DitchOoM

    Licensed under the Apache License, Version 2.0 (the "License");
    you may not use this file except in compliance with the License.
    You may obtain a copy of the License at

       http://www.apache.org/licenses/LICENSE-2.0

    Unless required by applicable law or agreed to in writing, software
    distributed under the License is distributed on an "AS IS" BASIS,
    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
    See the License for the specific language governing permissions and
    limitations under the License.

[docs]: https://ditchoom.github.io/socket/
[quic-docs]: https://ditchoom.github.io/socket/quic/intro
[trace-docs]: https://ditchoom.github.io/socket/quic/trace-capture
[http3-docs]: https://ditchoom.github.io/socket/http3/intro
