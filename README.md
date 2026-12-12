Socket
==========

See the [project website][docs] for documentation and APIs.

Cross-platform TCP + TLS with streaming, compression, and buffer pooling — same Kotlin code on JVM, Android, iOS, macOS, Linux, and Node.js.

## Why Socket?

| Concern | Without | With socket + buffer |
|---------|---------|---------------------|
| **Platform I/O** | Separate NIO, NWConnection, io_uring, net.Socket (and quiche per-platform for QUIC) | `ClientSocket.connect()` / `QuicConnection.connect()` |
| **TLS** | Configure SSLEngine, SecureTransport, OpenSSL, tls separately | `TransportConfig.Default.withTls(TlsConfig.Default)` |
| **Buffer management** | Platform-specific ByteBuffer / NSData / Uint8Array | `ReadBuffer` / `WriteBuffer` everywhere via `BufferFactory` |
| **Memory** | Manual pool or GC pressure | `BufferPool` with `withBuffer`, `BufferFactory.deterministic()` for I/O |
| **Stream parsing** | Roll your own accumulator | `StreamProcessor` |
| **Compression** | Platform-specific zlib | `compress()` / `decompress()` on ReadBuffer |
| **Line splitting** | Manual StringBuilder accumulator | `readFlowLines()` |
| **Streaming transforms** | Manual resetForRead + map boilerplate | `mapBuffer()`, `asStringFlow()` |
| **Backpressure** | Manual flow control | Built into Flow |
| **Coroutines** | Wrap callbacks in `suspendCancellableCoroutine` | Native suspend functions |
| **Cleanup** | try-finally everywhere | Lambda-scoped connections |

## Modules (5.0 names)

| Layer | Artifact | Package | Holds |
|-------|----------|---------|-------|
| Contracts | `io` | `com.ditchoom.io` | the byte layer: `ByteIn`/`ByteOut` and their verbs, `Deadline`, `ByteLink` and `drive` (internal), the chunk machinery (`.chunk`) |
| Contracts | `transport` | `com.ditchoom.transport` | config, failures, observer, resolver, the stream engines over `io`'s byte layer, the network-monitor bridge (`.network`) |
| Contracts | `network-monitor`, `outcome`, `sans-io` | `com.ditchoom.network`, `.outcome`, `.sansio` | unchanged |
| Transports | `tcp`, `udp` | `com.ditchoom.tcp`, `com.ditchoom.udp` | `ClientSocket`, `ServerSocket`, TLS; datagram channels |
| Transports | `quic` | `com.ditchoom.quic` (contract) and `.quiche` (engine) | QUIC client and server; one artifact for now, see below |
| Engines | `io-loop`, `quic-quiche-natives-<host>` | `com.ditchoom.io.loop` | the shared selector loops; quiche binaries per host |
| Protocols | `http1`, `http2`, `http3`, `http`, `webtransport` | `com.ditchoom.http.h1/.h2/.h3/.client`, `.webtransport` | `http3` also holds HTTP/3's client, server and WebTransport side (`.h3.client/.server/.webtransport`) |
| Tooling | `trace`, `testkit`, `testsuite`, `quic-trace-tools` | `com.ditchoom.trace`, `.testkit`, `.testsuite`, `.quic.trace.tools` | flight recorder, test kit, conformance harness |

`ClientSocket`, `ServerSocket` and TLS are in package `com.ditchoom.tcp` and `SocketAddress` is in `com.ditchoom.transport`, but they ship inside the `transport` and `udp` artifacts until the multiplexed-connection design step moves them.

## Installation

[![Maven Central](https://img.shields.io/maven-central/v/com.ditchoom/socket.svg)](https://central.sonatype.com/artifact/com.ditchoom/socket)

```kotlin
dependencies {
    // TCP and its TLS (api-depends on the shared contracts, com.ditchoom:transport)
    implementation("com.ditchoom:tcp:<latest-version>")
    // Buffer v4 — required (BufferFactory API, deterministic allocation, scatter-gather)
    implementation("com.ditchoom:buffer:4.0.0")
    // Optional: streaming transforms (mapBuffer, asStringFlow, lines)
    implementation("com.ditchoom:buffer-flow:<latest-version>")
    // Optional: compression
    implementation("com.ditchoom:buffer-compression:<latest-version>")
}
```

Find the latest versions on [Maven Central](https://central.sonatype.com/search?q=com.ditchoom).

### The network monitor (`transport`)

A transport that redials on its plan's backoff alone is what `ClientSocket.transport(...)` gives you. Set a network monitor on the config and a session waiting to dial again redials at once when the network returns or changes. A one-off `connect` never consults it; it always dials. The monitor's bridge (`withNetworkMonitor`) is in the `transport` artifact, which `tcp` brings; it was the separate `socket-network` artifact before 5.0.

```kotlin
val config = TransportConfig.Default.withNetworkMonitor()
val transport = ClientSocket.transport("broker.example.com", 1883, config)
```

### Sister modules: `quic` and `quic-quiche`

`quic` is the contract (`QuicConnection`, `QuicListener`, options and results); `quic-quiche` is the engine you pass at the call site (`QuicConnection.connect(Quiche, …)`), and depends on `quic`. QUIC client and server live in separate artifacts so the `transport` and `tcp` artifacts stay small for TCP-only consumers. Same buffer discipline and the same two forms as TCP: `connect(host, port, …)` and `bind(port, …)`, each answering an `Outcome`. The application protocol (ALPN) is a required `Alpn` argument: QUIC always negotiates one.

```kotlin
dependencies {
    implementation("com.ditchoom:quic-quiche:<latest-version>")
    // On a JVM (not Android): the QUIC library of each host the app runs on, or -all for every one.
    runtimeOnly("com.ditchoom:quic-quiche-natives-linux-x64:<latest-version>")
}

// Client: the handshake completes before the block runs (this: QuicConnection); the connection closes on block exit.
QuicConnection.connect(Quiche, "example.com", 443, Alpn("myproto")) {
    openStream { stream ->
        stream.send.send(buf, SendEnd.Finish)           // you keep `buf` and free it
        // Your block is lent the bytes; those it leaves unread are the next read's.
        stream.receive.read { it.readString() }
            .fold({ response -> response }, { why -> "no response: $why" })
    }
}.fold({ opened -> /* the block's value */ }, { why -> /* QuicRejected, Untrusted, NoCommonProtocol, Unreachable */ })

// Server: the UDP socket is bound for the block's lifetime (this: QuicListener).
QuicListener.bind(Quiche, 4433, Alpn("myproto"), QuicTlsConfig(certChainPath, privKeyPath)) {
    serve {                                   // this: QuicConnection, one per connection
        handleStreams { incoming ->
            // … echo, etc. …
        }
    }
}.orReturn { why -> return log("not serving: $why") }   // NotBound(port, why), QuicRejected
```

Backed by quiche on every platform: JVM/Android (JNI on JDK ≤20, FFM on JDK 21+), quiche cinterop on Linux native, and quiche cinterop on Apple (client UDP rides `NWConnection` for path-migration awareness; the server uses a dual-stack POSIX UDP socket). tvOS, watchOS and JS/wasmJs have no QUIC: every connect and bind answers `QuicRejected(QuicRefusal.Platform.NoQuic)`. A JVM without its host's `quic-quiche-natives` artifact answers `QuicRejected(QuicRefusal.Platform.NativesMissing)`, which names the artifact to add.

Each `QuicStream` has independent send/receive sides: `send.send(…)` / `receive.read { … }` for bytes and `receive.receive(decoder) { … }` for messages, the same verbs as a TCP socket's, `send.finish()` to half-close the send side (FIN) for request/response, `send.reset(code)` to abandon it and `receive.stop(code)` to ask the peer to stop sending.

Buffer ownership is asymmetric, and the scoped `read { … }` above exists so you do not have to hold it in your head: **`send` copies out of your buffer and takes no ownership** (you still own and free what you sent), while **`read` lends you the stream's own buffer for the block** and releases it on every exit path, exception and cancellation included. The read answers an `Outcome`: your block's value, or the `Failure` why it did not run (`End.PeerFinished`, `End.PeerReset`, how the connection ended, `DeadlinePassed`). Unreliable datagrams (RFC 9221) are available via `connection.datagrams` when `QuicOptions.datagrams` is `DatagramSupport.Enabled`.

Allocate send buffers from the connection's `bufferFactory` (defaults to `BufferFactory.network()` — the native-memory factory QUIC needs on every backend) and pair them with `use { }`; the connection reclaims streams on exit, but buffers are yours to free. A datagram handed a heap buffer (`BufferFactory.Default` on Linux native, `BufferFactory.managed()` anywhere) is rejected with a typed `QuicNativeMemoryRequiredException` before anything is sent.

#### Trace capture & retrace

A connection can record a **deterministic-replay trace** — every datagram, state transition, error, and path-stats snapshot, one clock, one line each — by setting `QuicOptions.trace` to `Tracing.Captured`. It's opt-in and zero-cost when off (the default). The sink is **typed**: it receives a `TraceEvent`, and `event.toString()` is the canonical `v1` line, so persisting is just an append:

```kotlin
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.transport.trace.TraceSink

val out = File("captured.trace").bufferedWriter()
val opts = QuicOptions.Default.withTrace(
    Tracing.Captured(QuicTraceCapture(sink = TraceSink { event -> synchronized(out) { out.appendLine(event.toString()) } })),
)
QuicConnection.connect(Quiche, "example.com", 443, Alpn("myproto"), opts) { /* … every packet is recorded … */ }
```

On a minified release build (R8/ProGuard, Android **or** JVM), the class names in `STATE`/`ERROR` lines are obfuscated — capture uses **qualified** names precisely so they can be mapped back afterward (no keep-rules; keep your `mapping.txt`). The `quic-trace-tools` artifact retraces them offline:

```kotlin
// build.gradle.kts:  repositories { google(); mavenCentral() }
//                    implementation("com.ditchoom:quic-trace-tools:<latest-version>")
import com.ditchoom.quic.trace.tools.TraceDeobfuscator

val readable = TraceDeobfuscator.fromMapping(File("mapping.txt").readText())
    .deobfuscateAll(File("captured.trace").readLines())
```

See the [Trace Capture & Retrace][trace-docs] guide for per-connection server sinks, the connectivity tap, and the full event model.

#### HTTP/3 & WebTransport — `http3`

`http3` builds HTTP/3 (RFC 9114, with QPACK + server push) and WebTransport (RFC 9220) on top of `quic`:

```kotlin
// HTTP/3 client request/response
withHttp3Connection(Quiche, "example.com", 443) {
    val response = request(Http3Request(method = "GET", authority = "example.com", path = "/"))
    val body = response.readFullBody()
    body.freeIfNeeded() // you own the body buffer
    response.close()
}

// WebTransport session with its own multiplexed streams + datagrams
withHttp3Connection(Quiche, "example.com", port, webTransport = WebTransportOptions(maxSessions = 4)) {
    val session = connectWebTransport(authority = "example.com", path = "/wt")
    val stream = session.openBidiStream()
    stream.write(buf); stream.shutdownSend()
    session.close()
}
```

See the [QUIC][quic-docs] and [HTTP/3 & WebTransport][http3-docs] guides for the full API, including server roles, datagrams, and session drain/close.

## Quick Example

```kotlin
// Connect, write, read; the socket closes when the block ends: on return, throw or cancel.
// Same code on JVM, Android, iOS/macOS, Linux and Node.js.
val config = TransportConfig.Default.withTls(TlsConfig.Default)
val response =
    ClientSocket.connect("example.com", 443, config) {          // this: ClientSocket
        writeString("GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n")
        readString()
    }.orReturn { why -> return log("no connection: $why") }    // Unreachable, Untrusted, NoCommonProtocol
```

The long-lived form answers the socket itself, the caller's to close:

```kotlin
val socket = ClientSocket.connect("localhost", 9000).orReturn { return it }
```

## Failures are values

A connect never throws for a network outcome: it answers an `Outcome`, whose failure says why there is no connection.
The block form's failure is only the dial's; what the block returns is its own value.

```kotlin
ClientSocket.connect("example.com", 443, config) { readString() }.fold(
    { text -> show(text) },
    { why ->
        when (why) {
            is Unreachable -> retryLater(why.why)        // refused, no route, timed out, unknown host
            is Untrusted -> warn(why.why)                // the server's certificate was not trusted
            is NoCommonProtocol -> warn(why.offered)     // ALPN: the server speaks none of these
            else -> log(why)
        }
    },
)
```

TLS is a setting of the config, `TransportConfig.withTls(TlsConfig)`. Every socket says what it carries in `tls`:
`Tls.Negotiated(alpn, version, resumption)` or `Tls.None`.

## Real-Time Streaming over TLS

```kotlin
ClientSocket.connect("broker.example.com", 8883, TransportConfig.Default.withTls(TlsConfig.Default)) {
    writeString("SUBSCRIBE events\n")
    readFlowLines().collect { line -> println(line) }
} // socket closed automatically
```

## Streaming as a Flow

Return a cold Flow: the socket opens on collection and closes when done:

```kotlin
fun streamEvents(host: String): Flow<String> = flow {
    ClientSocket.connect(host, 8883, TransportConfig.Default.withTls(TlsConfig.Default)) {
        writeString("SUBSCRIBE events\n")
        emitAll(readFlowLines())
    }.orReturn { throw IOException("no connection: $it") }
}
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

## Server Example

```kotlin
ServerSocket.bind(7000) {                       // this: BoundServer; unbound when the block returns
    log("listening on $port")
    serve {                                     // this: ClientSocket, one per accepted connection
        writeString(readString())               // echo
    }                                           // a handler that throws ends only its own connection
}.orReturn { why -> return log("not bound: $why") }   // NotBound(port, why)

// Long-lived: port 0 takes an ephemeral port.
val server = ServerSocket.bind(0).orReturn { return it }
val client = ClientSocket.connect("localhost", server.port).orReturn { return it }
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
| JVM 1.8+ | Non-blocking `SocketChannel` on the library's own selector loops, on every OS |
| Android | Non-blocking `SocketChannel` on the library's own selector loops |
| iOS/macOS/tvOS/watchOS | `NWConnection` (Network.framework) |
| Linux (x64/arm64) | `io_uring` (kernel 5.1+, static OpenSSL) |
| Node.js | `net.Socket` |
| Browser | Not supported (throws `UnsupportedOperationException`) |

**QUIC / HTTP&#8203;/3 / WebTransport** (`quic` and friends) — Cloudflare quiche on *every*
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
