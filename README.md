Socket
==========

See the [project website][docs] for documentation and APIs.

Cross-platform TCP + TLS with streaming, compression, and buffer pooling — same Kotlin code on JVM, Android, iOS, macOS, Linux, and Node.js.

## Why Socket?

| Concern | Without | With socket + buffer |
|---------|---------|---------------------|
| **Platform I/O** | Separate NIO, NWConnection, epoll, net.Socket (and quiche per-platform for QUIC) | `connectTcp()` / `connectQuic()` |
| **TLS** | Configure SSLEngine, SecureTransport, BoringSSL, tls separately | `connectTcp(dial, TlsConfig.Default)` |
| **Buffer management** | Platform-specific ByteBuffer / NSData / Uint8Array | `ReadBuffer` / `WriteBuffer` everywhere via `BufferFactory` |
| **Memory** | Manual pool or GC pressure | `BufferPool.io`: reads lend you its memory, `write { }` builds in it |
| **Partial reads** | Roll your own accumulator | A read leaves the bytes it does not take for the next read |
| **Compression** | Platform-specific zlib | `compress()` / `decompress()` on ReadBuffer |
| **Backpressure** | Manual flow control | A read block that suspends holds the peer back |
| **Coroutines** | Wrap callbacks in `suspendCancellableCoroutine` | Native suspend functions |
| **Cleanup** | try-finally everywhere | Block-scoped connections |

## Modules (5.0 names)

| Layer | Artifact | Package | Holds |
|-------|----------|---------|-------|
| Contracts | `io` | `com.ditchoom.io` | the byte layer: `ByteIn`/`ByteOut` and their verbs, `Deadline`, `ByteLink` and `drive` (internal), the chunk machinery (`.chunk`) |
| Contracts | `transport` | `com.ditchoom.transport` | config, failures, observer, resolver, the stream engines over `io`'s byte layer, the network-monitor bridge (`.network`) |
| Contracts | `network-monitor`, `outcome`, `sans-io` | `com.ditchoom.network`, `.outcome`, `.sansio` | unchanged |
| Transports | `tcp`, `udp` | `com.ditchoom.tcp`, `com.ditchoom.udp` | `TcpConnection`, `TcpListener`, TLS; datagram channels |
| Transports | `quic` | `com.ditchoom.quic` (contract) and `.quiche` (engine) | QUIC client and server; one artifact for now, see below |
| Engines | `io-loop`, `quic-quiche-natives-<host>` | `com.ditchoom.io.loop` | the shared selector loops; quiche binaries per host |
| Protocols | `http1`, `http2`, `http3`, `http`, `webtransport` | `com.ditchoom.http.h1/.h2/.h3/.client`, `.webtransport` | `http3` also holds HTTP/3's client, server and WebTransport side (`.h3.client/.server/.webtransport`) |
| Tooling | `trace`, `testkit`, `testsuite`, `quic-trace-tools` | `com.ditchoom.trace`, `.testkit`, `.testsuite`, `.quic.trace.tools` | flight recorder, test kit, conformance harness |

`TcpConnection`, `TcpListener` and TLS are in package `com.ditchoom.tcp` and `SocketAddress` is in `com.ditchoom.transport`, but they ship inside the `transport` and `udp` artifacts until the multiplexed-connection design step moves them.

## Installation

[![Maven Central](https://img.shields.io/maven-central/v/com.ditchoom/socket.svg)](https://central.sonatype.com/artifact/com.ditchoom/socket)

```kotlin skip="Gradle build script"
dependencies {
    // TCP and its TLS (api-depends on the shared contracts, com.ditchoom:transport, and on the buffer library)
    implementation("com.ditchoom:tcp:<latest-version>")
    // Optional: compression
    implementation("com.ditchoom:buffer-compression:<latest-version>")
}
```

Find the latest versions on [Maven Central](https://central.sonatype.com/search?q=com.ditchoom).

### The network monitor (`transport`)

A transport that redials on its plan's backoff alone is what `TcpConnection.transport(...)` gives you. Set a network monitor on the config and a session waiting to dial again redials at once when the network returns or changes. A one-off `connect` never consults it; it always dials. The monitor's bridge (`withNetworkMonitor`) is in the `transport` artifact, which `tcp` brings; it was the separate `socket-network` artifact before 5.0.

```kotlin
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.network.withNetworkMonitor

// The session API this transport serves is still experimental.
@OptIn(ExperimentalSansIoApi::class)
val config = TransportConfig.Default.withNetworkMonitor()

@OptIn(ExperimentalSansIoApi::class)
val transport = TcpConnection.transport(Dial("broker.example.com", 8883), TlsConfig.Default, config = config)
```

### Sister modules: `quic` and `quic-quiche`

`quic` is the contract (`QuicConnection`, `QuicListener`, options and results); `quic-quiche` is the engine you pass at the call site (`connectQuic(Quiche, …)`), and depends on `quic`. QUIC client and server live in separate artifacts so the `transport` and `tcp` artifacts stay small for TCP-only consumers. Same buffer discipline and the same two forms as TCP: `connect(host, port, …)` and `bind(port, …)`, each answering an `Outcome`. The application protocol (ALPN) is a required `Alpn` argument: QUIC always negotiates one.

```kotlin skip="Gradle build script"
dependencies {
    implementation("com.ditchoom:quic-quiche:<latest-version>")
    // On a JVM (not Android): the QUIC library of each host the app runs on, or -all for every one.
    runtimeOnly("com.ditchoom:quic-quiche-natives-linux-x64:<latest-version>")
}
```

```kotlin given="identity: TlsIdentity"
// Client: the handshake completes before the block runs (this: QuicConnection); the connection closes on block exit.
val reply = connectQuic(Quiche, Dial("example.com", 443), Alpn("myproto")) {
    openStream {
        write { writeText("hello") }                    // built in the stream's own memory: nothing to free
            .fold({ closeWrite() }, { Outcome.failed(it) }) // our FIN: the request is complete
            // Your block is lent the bytes; those it leaves unread are the next read's.
            .fold({ read { readString() } }, { Outcome.failed(it) })
    }
}
reply.fold({ opened -> println(opened) }, { why -> println(why) }) // QuicRejected, Untrusted, NoCommonProtocol, NotOpened

// Server: the UDP socket is bound for the block's lifetime (this: QuicListener). `identity` is the TlsIdentity a TCP server takes.
bindQuic(Quiche, BindTo.anyAddress(Port(4433)), Alpn("myproto"), QuicTlsConfig.of(identity)) {
    serve {                                   // this: QuicConnection, one per connection
        acceptEachStream {
            if (this is QuicStream) readEach { write(this) } // echo
        }
    }
}.orReturn { return Outcome.failed(it) }      // NotBound, QuicRejected
```

Backed by quiche on every platform: JVM/Android (JNI on JDK ≤20, FFM on JDK 21+), quiche cinterop on Linux native, and quiche cinterop on Apple (client UDP rides `NWConnection` for path-migration awareness; the server uses a dual-stack POSIX UDP socket). tvOS, watchOS and JS/wasmJs have no QUIC: every connect and bind answers `QuicRejected(QuicRefusal.Platform.NoQuic)`. A JVM without its host's `quic-quiche-natives` artifact answers `QuicRejected(QuicRefusal.Platform.NativesMissing)`, which names the artifact to add.

Each `QuicStream` has independent send/receive sides, and is itself a `ByteIn` and a `ByteOut`: `write { … }` and `read { … }` for bytes and `read(decoder) { … }` for messages, the same verbs as a TCP socket's, `send.closeWrite()` to half-close the send side (FIN) for request/response, `send.reset(code)` to abandon it and `receive.stop(code)` to ask the peer to stop sending.

Buffer ownership is asymmetric, and the scoped verbs above exist so you do not have to hold it in your head: **`write { … }` builds in the stream's own memory and the library frees it**, **`send.write(buffer)` only borrows your buffer** (you still own and free what you sent), and **`read` lends you the stream's own buffer for the block** and releases it on every exit path, exception and cancellation included. The read answers an `Outcome`: your block's value, or the `Failure` why it did not run (`End.PeerFinished`, `End.PeerReset`, how the connection ended, `DeadlinePassed`). Unreliable datagrams (RFC 9221) are available via `connection.datagrams` when `QuicOptions.datagrams` is `DatagramSupport.Enabled`.

Allocate send buffers from the connection's `bufferFactory` (defaults to `BufferPool.io` — the native-memory factory QUIC needs on every backend) and free them in a `finally`; the connection reclaims streams on exit, but buffers you allocate are yours to free. A datagram handed a heap buffer (`BufferFactory.Default` on Linux native, `BufferFactory.managed()` anywhere) is rejected with a typed `QuicNativeMemoryRequiredException` before anything is sent.

#### Trace capture & retrace

A connection can record a **deterministic-replay trace** — every datagram, state transition, error, and path-stats snapshot, one clock, one line each — by setting `trace` of the QUIC options to `Tracing.Captured` (marked `@ExperimentalSansIoApi`: opt in to use it). It's opt-in and zero-cost when off (the default). The sink is **typed**: it receives a `TraceEvent`, and `event.toString()` is the canonical `v1` line, so persisting is just an append:

```kotlin
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.trace.TraceSink
import java.io.File

val out = File("captured.trace").bufferedWriter()
val opts = QuicClientOptions.Default.withTrace(
    Tracing.Captured(QuicTraceCapture.sharing(TraceSink { event -> out.write(event.toString() + "\n") })),
)
connectQuic(Quiche, Dial("example.com", 443), Alpn("myproto"), opts) { /* … every packet is recorded … */ }
```

On a minified release build (R8/ProGuard, Android **or** JVM), the class names in `STATE`/`ERROR` lines are obfuscated — capture uses **qualified** names precisely so they can be mapped back afterward (no keep-rules; keep your `mapping.txt`). The `quic-trace-tools` artifact retraces them offline:

```kotlin
// build.gradle.kts:  repositories { google(); mavenCentral() }
//                    implementation("com.ditchoom:quic-trace-tools:<latest-version>")
import com.ditchoom.quic.trace.tools.TraceDeobfuscator
import java.io.File

val readable = TraceDeobfuscator.fromMapping(File("mapping.txt").readText())
    .deobfuscateAll(File("captured.trace").readLines())
```

See the [Trace Capture & Retrace][trace-docs] guide for per-connection server sinks, the connectivity tap, and the full event model.

#### HTTP/3 & WebTransport — `http3`

`http3` builds HTTP/3 (RFC 9114, with QPACK) and WebTransport (RFC 9220) on top of `quic`:

```kotlin given="out: WriteBuffer"
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.request
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.http.h3.webtransport.Http3WebTransport
import com.ditchoom.webtransport.connectWebTransport

// HTTP/3 client request/response
connectHttp3(Quiche, Origin.Https("example.com", 443)) {
    request(Http3Request(method = Method.Get, authority = Authority("example.com"), path = RequestTarget.Root)) {
        body.readEach { readInto(out) } // `this` is the response; it is released when the block ends
    }
}

// WebTransport session with its own multiplexed streams + datagrams; the same call in a browser, with its engine
connectWebTransport(Http3WebTransport(Quiche), Url.Https("https://example.com/wt")) { // this: WebTransportSession
    datagrams.send("ping".toReadBuffer())
    acceptEach { arrival ->
        when (arrival) {
            is Arrival.Confirmed -> arrival.stream.readEach { readInto(out) }
            // Sent before the handshake was done, so a recording of it could be played again: wait until it is.
            is Arrival.Early -> arrival.confirmed().fold({ it.readEach { readInto(out) } }, { println("the session ended first: $it") })
        }
    }
}
```

See the [QUIC][quic-docs] and [HTTP/3 & WebTransport][http3-docs] guides for the full API, including server roles, datagrams, and session drain/close.

## Quick Example

```kotlin
// Connect, write, read; the socket closes when the block ends: on return, throw or cancel.
// Same code on JVM, Android, iOS/macOS, Linux and Node.js.
val tlsConfig = TlsConfig.Default
val response: Outcome<String, Failure> =
    connectTcp(Dial("example.com", 443), tlsConfig) {          // this: TcpConnection
        write { writeText("GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n") }
            .fold({ read { readString() } }, { Outcome.failed(it) })
    }.orReturn { return Outcome.failed(it) }                    // NotOpened, Untrusted, NoCommonProtocol
```

The block runs with the socket as its receiver, and the socket is closed when the block returns, throws or is cancelled. A connection that lives
longer than one block belongs to an owner instead: `connectionScope { val socket = connectTcp(…) }`, or a `ConnectionScope` your app keeps.

## Failures are values

A connect never throws for a network outcome: it answers an `Outcome`, whose failure says why there is no connection.
The block form's failure is only the dial's; what the block returns is its own value.

```kotlin
val tlsConfig = TlsConfig.Default
connectTcp(Dial("example.com", 443), tlsConfig) { read { readString() } }.fold(
    { text -> println(text) },
    { why ->
        when (why) {
            is NotOpened -> println("retry later: $why")               // refused, no route, timed out, unknown host (a case of NotOpened)
            is Untrusted -> println("not trusted: ${why.why}")          // the server's certificate was not trusted
            is NoCommonProtocol -> println("no ALPN: ${why.offered}")   // ALPN: the server speaks none of these
            else -> println(why)
        }
    },
)
```

TLS is the `tls` argument of `connectTcp`, a `TlsConfig`. Every socket says what it carries in `tls`:
`Tls.Negotiated(alpn, version, resumption)` or `Tls.None`.

## Real-Time Streaming over TLS

```kotlin
val tlsConfig = TlsConfig.Default
val ended: Failure =
    connectTcp(Dial("broker.example.com", 8883), tlsConfig) {
        write { writeText("SUBSCRIBE events\n") }
            .fold({ readEach { println(readString()) } }, { it })
    }.orReturn { return Outcome.failed(it) } // socket closed automatically
```

## Streaming as a Flow

Return a cold Flow: the socket opens on collection and closes when done:

```kotlin
fun streamEvents(host: String): Flow<String> =
    flow {
        val tlsConfig = TlsConfig.Default
        connectTcp(Dial(host, 8883), tlsConfig) {
            write { writeText("SUBSCRIBE events\n") }
                .fold({ readEach { emit(readString()) } }, { it })
        }.orReturn { error("no connection: $it") }
    }
```

## Scatter-Gather Writes

`write { }` builds a message in the socket's own memory and sends it as one write, so a header and a payload need no gathering call:

```kotlin given="socket: TcpConnection, payload: ReadBuffer"
socket.write {
    writeInt(payload.remaining())
    write(payload) // copies the payload's remaining bytes; you still own `payload`
}.orReturn { return Outcome.failed(it) }
```

## Server Example

```kotlin
bindTcp(BindTo.anyAddress(Port(7000)), ServerTls.Plaintext) {                       // this: TcpListener; unbound when the block returns
    println("listening on $port")
    serve {                                     // this: TcpConnection, one per accepted connection
        readEach { write(this) }                // echo each read back, in place
    }                                           // a handler that throws ends only its own connection
}.orReturn { return Outcome.failed(it) }        // NotBound
```

## Part of the DitchOoM Stack

Socket builds on the [buffer](https://github.com/DitchOoM/buffer) library for memory management: the `BufferFactory` API, `BufferFactory.deterministic()` for native memory with explicit cleanup, and `BufferPool.io`, the pool the sockets use:

```
┌──────────────────────────────────┐
│  Your Protocol (MQTT, WS, ...)   │
├──────────────────────────────────┤
│  tcp (TCP + TLS)                 │  ← com.ditchoom:tcp
├──────────────────────────────────┤
│  buffer-compression (optional)   │  ← com.ditchoom:buffer-compression
├──────────────────────────────────┤
│  buffer                          │  ← com.ditchoom:buffer
└──────────────────────────────────┘
```

**Buffer allocation strategies used by socket internally:**

| Path | Factory | Why |
|------|---------|-----|
| TLS handshake/unwrap (JVM) | `BufferFactory.deterministic()` | SSLEngine needs direct ByteBuffers with explicit cleanup |
| NIO read buffers (JVM) | `BufferFactory.deterministic()` | Channel reads require native memory |
| Socket I/O (Linux) | `BufferFactory.deterministic()` | The system calls and the TLS library take native addresses |
| General-purpose | `BufferFactory.Default` | Platform-optimal allocation, GC-managed |

## Platform Support

**TCP + TLS** (core `socket` module):

| Platform | Implementation |
|----------|---------------|
| JVM 1.8+ | Non-blocking `SocketChannel` on the library's own selector loops, on every OS |
| Android | Non-blocking `SocketChannel` on the library's own selector loops |
| iOS/macOS/tvOS/watchOS | `NWConnection` (Network.framework) |
| Linux (x64/arm64) | epoll, with and without TLS (static TLS library, no io_uring needed) |
| Node.js | `net.Socket` |
| Browser | Not supported (throws `UnsupportedOperationException`) |

**QUIC / HTTP&#8203;/3 / WebTransport** (`quic` and friends) — Cloudflare quiche on *every*
platform, Apple included. There is no Network.framework-native QUIC backend:

| Platform | Implementation |
|----------|---------------|
| JVM / Android | quiche via FFM (JDK 21+) or JNI (JDK ≤20) |
| Linux (x64/arm64) | quiche cinterop, static `libquiche.a`, UDP on an epoll loop (no io_uring needed) |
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
