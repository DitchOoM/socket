---
sidebar_position: 1
title: "Recipe: Building a Protocol Client"
---

# Recipe: Building a Protocol Client

This guide walks through building a real protocol client using the full DitchOoM stack. Each layer adds a capability — start with the simplest approach and add complexity only when needed.

## The Stack

```
┌──────────────────────────────────┐
│  Your Protocol (MQTT, WS, ...)   │
├──────────────────────────────────┤
│  buffer-compression (optional)   │  compress()/decompress() on PlatformBuffer
├──────────────────────────────────┤
│  TcpConnection / TcpListener     │  read { }, readEach { }, write { }
│  ├─ BufferPool.io  ← pooled native memory, lent to reads
│  └─ Outcome        ← every call answers a value or a Failure
├──────────────────────────────────┤
│  PlatformBuffer                  │  same types everywhere
└──────────────────────────────────┘
```

## Dependencies

```kotlin skip="Gradle build script"
// build.gradle.kts
dependencies {
    implementation("com.ditchoom:tcp:<version>")
    // Optional: compression
    implementation("com.ditchoom:buffer-compression:<version>")
}
```

## Layer 1: Request/Response

The simplest use: connect, write, read, close. The block scope handles cleanup:

```kotlin
val tlsConfig = TlsConfig.Default
val response: Outcome<String, Failure> =
    connectTcp(Dial("api.example.com", 443), tlsConfig) {
        write { writeText("GET /health HTTP/1.1\r\nHost: api.example.com\r\nConnection: close\r\n\r\n") }
            .fold({ read { readString() } }, { Outcome.failed(it) })
    }.orReturn { return Outcome.failed(it) }
// Socket closed automatically. Same code on JVM, iOS, Linux, Node.js.
```

**What the library handles for you:**
- TLS handshake (SSLEngine on JVM, Network.framework on Apple, BoringSSL on Linux)
- SNI (Server Name Indication) for virtual hosting
- Certificate validation against system trust stores
- Coroutine-friendly suspend I/O (no callbacks, no thread pools)
- Resource cleanup on block return

## Layer 2: Persistent Streaming

For connections that stay open (event streams, pub/sub, log tailing), use `readEach`. It reads again and again until the connection ends and answers how it ended:

```kotlin
val tlsConfig = TlsConfig.Default
val ended: Failure =
    connectTcp(Dial("broker.example.com", 8883), tlsConfig) {
        write { writeText("SUBSCRIBE events\n") }
            .fold({ readEach { println(readString()) } }, { it })
    }.orReturn { return Outcome.failed(it) }
```

A read gives you the bytes that have arrived, which need not be a whole line. When your protocol has messages, give `readEach` a decoder: `readEach(decoder) { message -> ... }` runs the block once per whole message.

## Layer 3: Return a Flow

Wrap the connection in a cold Flow. The socket opens when collection starts and closes when done:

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

Now you get the full power of Flow composition:

```kotlin given="scope: CoroutineScope"
// Filter, limit, compose
streamEvents("broker.example.com")
    .filter { "critical" in it }
    .take(100) // closes the socket after 100 events
    .collect { println(it) }

// Launch in a scope
streamEvents("broker.example.com")
    .onEach { process(it) }
    .launchIn(scope)

// Combine multiple streams
merge(
    streamEvents("broker-1.example.com"),
    streamEvents("broker-2.example.com"),
).collect { event -> println(event) }
```

**What the streaming API gives you:**

| Concern | How |
|---------|-----|
| **Backpressure** | A slow collector holds `readEach` in its block, so nothing more is read |
| **Cancellation** | `.take(N)`, scope cancel, or exception closes the socket |
| **Composition** | `filter`, `map`, `take`, `zip`, `combine` — all Flow operators |
| **Lazy connection** | Cold Flow — socket only opens when collection starts |
| **Cleanup** | The connect block closes the socket on any exit path |

## Layer 4: Bidirectional Streaming

Read and write simultaneously using coroutines. A write may be called from many coroutines, and each call sends its bytes whole:

```kotlin given="host: String, port: Int, commands: ReceiveChannel<String>"
val tlsConfig = TlsConfig.Default
connectTcp(Dial(host, port), tlsConfig) {
    coroutineScope {
        // Writer: send commands
        launch {
            for (command in commands) {
                write { writeText("$command\n") }.orReturn { return@launch }
            }
        }

        // Reader: process responses
        readEach { println(readString()) }
    }
}.orReturn { return Outcome.failed(it) }
```

### Header and Payload

When your protocol has a header + payload pattern, build both in one `write { }`. The bytes are written in the socket's own
memory and sent as one write, so no other caller's bytes land between the header and the payload:

```kotlin given="socket: TcpConnection, messageType: Int, payload: ReadBuffer"
socket.write {
    writeInt(messageType)
    writeInt(payload.remaining())
    write(payload) // copies the payload's remaining bytes; you still own `payload`
}.orReturn { return Outcome.failed(it) }
```

`payload` is yours to free afterwards. See [Memory: who owns a buffer](../core-concepts/memory-ownership).

### Internal Buffer Allocation

The socket library uses native memory for I/O paths, because TLS handlers, NIO channels, and epoll sockets all work best with native memory access (`nativeAddress`). The config's `bufferFactory` defaults to `BufferPool.io` and can be overridden:

```kotlin
val config = TransportConfig.Default.withBufferFactory(BufferFactory.deterministic())
```

## Layer 5: Compressed, Length-Prefixed Frames

For protocols that exchange many messages, put a length in front of each frame. Write the length and the compressed bytes in one `write { }`:

```kotlin
import com.ditchoom.buffer.compression.*

suspend fun TcpConnection.sendCompressed(text: String): Outcome<Unit, Failure> {
    // The compressed buffer is yours, so free it in `finally`.
    val compressed = compress(text.toReadBuffer(), CompressionAlgorithm.Gzip).getOrThrow()
    try {
        return write {
            writeInt(compressed.remaining())
            write(compressed)
        }
    } finally {
        compressed.freeIfNeeded()
    }
}
```

Read the length, then the frame. A read leaves the bytes it does not take for the next read, so the frame can follow the length in the same chunk. The length is
the other side's word, so hold it to a limit of your protocol before you allocate: four bytes could ask for 2 GiB.

```kotlin
import com.ditchoom.buffer.compression.*
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Limit

val MAX_FRAME = 64 * 1024

suspend fun TcpConnection.receiveCompressed(): Outcome<String, Failure> {
    val length = read(atLeast = 4) { readInt() }.orReturn { return Outcome.failed(it) }
    if (length !in 1..MAX_FRAME) return Outcome.failed(End.Overrun(Limit.MessageBytes, MAX_FRAME.toLong()))
    val frame = BufferFactory.Default.allocate(length.bytes)
    try {
        var filled = 0
        while (filled < length) {
            filled += read { readInto(frame) }.orReturn { return Outcome.failed(it) }
        }
        frame.resetForRead()
        val plain = decompress(frame, CompressionAlgorithm.Gzip).getOrThrow()
        try {
            return Outcome.ok(plain.readText(plain.remaining()))
        } finally {
            plain.freeIfNeeded()
        }
    } finally {
        frame.freeIfNeeded()
    }
}
```

A small frame can hold a lot: gzip packs up to about a thousand to one, so 64 KiB can become 64 MiB here. If that is too much for your app,
unpack with a `StreamingDecompressor`, which hands you the text piece by piece, and stop at your limit.

## Layer 6: Large Data with Constant Memory

Process millions of records with backpressure. While a read block runs, nothing more is read, so a slow consumer slows the sender instead of filling memory:

```kotlin given="host: String, port: Int"
connectTcp(Dial(host, port), TlsConfig.Default) {
    readEach { process(readString()) }
}.orReturn { return Outcome.failed(it) }
```

Your protocol runs over datagrams, or you carry the bytes yourself? See [Writing a protocol or an engine](./protocols-and-engines).

## Server Side: Accept + Echo

The same APIs work for servers:

```kotlin
bindTcp(BindTo.anyAddress(Port(9000)), ServerTls.Plaintext) {
    serve {
        readEach { write(this) }               // the bytes are lent: sent in place, never copied
    }
}.orReturn { return Outcome.failed(it) }
```

## What You Get for Free

The key value of this stack is what you **don't** have to write:

| Concern | Without this library | With socket + buffer |
|---------|---------------------|---------------------|
| **Platform I/O** | Separate implementations for NIO, NWConnection, epoll, net.Socket | One `connectTcp()` call |
| **QUIC backend** | Bind quiche (or another stack) per platform yourself | One `connectQuic()` call — quiche everywhere |
| **TLS** | Configure SSLEngine, SecureTransport, BoringSSL, and Node tls module separately | `connectTcp(dial, TlsConfig.Default)` |
| **Buffer management** | Platform-specific ByteBuffer / NSData / Uint8Array | `PlatformBuffer` everywhere |
| **Memory** | Manual pool management or GC pressure | `BufferPool.io`, lent to every read |
| **Partial reads** | Roll your own accumulator | A read leaves the bytes it does not take for the next read |
| **Compression** | Platform-specific zlib bindings | `compress()` / `decompress()` |
| **Backpressure** | Manual flow control | A read block that suspends holds the peer back |
| **Coroutines** | Wrap callbacks in `suspendCancellableCoroutine` | Native suspend functions |
| **Resource cleanup** | Try-finally everywhere | Block-scoped connections, auto-close on exit |

## Platform-Native Performance

Each platform uses its fastest available I/O primitive — no abstraction penalty:

- **Linux**: epoll loops with zero-copy reads and writes for TCP; with TLS the same loops carry the records. The TLS library is statically linked for glibc compatibility.
- **Apple**: `NWConnection` via Network.framework for TCP/TLS — the same API that Safari and system services use. Zero-copy NSData buffer integration. (QUIC on Apple is quiche, not Network.framework — see [Apple platforms](../platforms/apple).)
- **JVM/Android**: Non-blocking NIO `SocketChannel` on the library's own selector loops. Uses `BufferFactory.deterministic()` for direct `ByteBuffer` allocation with explicit cleanup.
- **Node.js**: Native `net.Socket` and `tls` module with proper backpressure handling.
