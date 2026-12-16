---
sidebar_position: 1
title: Client Socket
---

# Client Socket

The `ClientSocket` interface is the primary API for connecting to remote servers. It extends `Reader` and `Writer`.

## Connecting

`ClientSocket.connect(host, port, config)` answers an `Outcome`: the socket, or why there is none (`Unreachable`,
`Untrusted`, `NoCommonProtocol`). The block form runs with the socket as its receiver and closes it when the block
returns, throws or is cancelled. A socket exists only inside its block: there is no long-lived handle.

```kotlin
val config = TransportConfig.Default.withConnectTimeout(15.seconds)
val text = ClientSocket.connect("example.com", 80, config) { readString() }.orReturn { return it }
```

## Reading

A read lends you the socket's own bytes, valid only inside the block. Read what you need there, or `copy()` it; see
[Memory: who owns a buffer](./memory-ownership).

```kotlin
// One read: wait for 4 bytes, decode them in place.
val length = socket.read(atLeast = 4) { readInt() }.orReturn { return it }

// Keep bytes past the block: copy() gives you a buffer you own and must free.
val kept = socket.read { copy() }.orReturn { return it }
try {
    process(kept)
} finally {
    kept.freeIfNeeded()
}

// Read until the stream ends.
val end = socket.readEach { readInto(file) }
```

## Streaming Patterns

### Persistent Streaming

Keep a connection open and process data as it arrives:

```kotlin
ClientSocket.connect("broker.example.com", 8883, TransportConfig.Default.withTls(TlsConfig.Default)) {
    writeString("SUBSCRIBE events\n")
    readFlowLines().collect { line ->
        println(line)
    }
}.orReturn { return it }
```

### Returning a Flow

Wrap a connection in a cold Flow — the socket opens when collection starts and closes when done:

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

### Streaming with Compression

Compose `mapBuffer`, `asStringFlow`, and `lines` from `buffer-flow`:

```kotlin
socket.readFlow()
    .mapBuffer { decompress(it, Gzip).getOrThrow() }
    .asStringFlow()
    .lines()
    .collect { line -> process(line) }
```

### Large Data with Constant Memory

Process millions of records without accumulating them in memory. Backpressure is built into Flow — a slow collector suspends `read()`:

```kotlin
ClientSocket.connect(host, port) {
    readFlowLines()
        .take(1_000_000)  // stop after N records, socket auto-closes
        .collect { line ->
            db.insert(parseLine(line))
        }
}.orReturn { return it }
```

## Writing

```kotlin
// Build a message in place: the library owns the memory and frees it.
socket.write { writeInt(42); writeText("hello") }.orReturn { return it }

// Send a typed value; nothing to free.
socket.write(value, encoder).orReturn { return it }

// Send a buffer you own: it is borrowed until the call returns, then you free it.
try {
    socket.write(buffer).orReturn { return it }
} finally {
    buffer.freeNativeMemory()
}
```

Each call sends all of its bytes whole, and may be called from many coroutines. See
[Memory: who owns a buffer](./memory-ownership) for which calls free for you.

## Buffer Factory

`ClientSocket` exposes a `bufferFactory` property that controls how internal read buffers are allocated. The default is `BufferFactory.deterministic()`, which provides native memory with explicit cleanup -- required for I/O paths that need `nativeAddress` (TLS handler, NIO channels, io_uring).

```kotlin
ClientSocket.connect("example.com", 80) {
    // Check the default factory (deterministic for I/O paths)
    println(bufferFactory) // BufferFactory.deterministic()

    // Override with a custom factory before first read
    bufferFactory = BufferFactory.Default
}
```

You can also set the factory via `ConnectionOptions`:

```kotlin
SocketConnection.connect(
    hostname = "example.com",
    port = 443,
    options = ConnectionOptions(
        config = TransportConfig.Default.withTls(TlsConfig.Default),
        bufferFactory = BufferFactory.deterministic(), // default
    ),
) { conn ->
    // ...
}
```

## Connection State

```kotlin
val isOpen: Boolean = socket.isOpen()
val localPort: Int = socket.localPort()
val remotePort: Int = socket.remotePort()
```

## Closing

```kotlin
socket.close()
```

Or use the lambda variant for automatic cleanup:

```kotlin
val result = ClientSocket.connect(hostname, port) {
    writeString("request")
    readString()
}.orReturn { return it } // socket closed when lambda returns
```

## SocketConnection (Pool + Stream)

For protocol implementations that need a buffer pool and stream processor, use `SocketConnection`:

```kotlin
SocketConnection.connect(
    hostname = "example.com",
    port = 443,
    options = ConnectionOptions(
        config = TransportConfig.Default.withTls(TlsConfig.Default),
        maxPoolSize = 64,
        readTimeout = 10.seconds,
    ),
) { conn ->
    // Use the buffer pool
    conn.withBuffer { buffer ->
        buffer.writeString("GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n")
        buffer.resetForRead()
        conn.write(buffer)
    }

    // Read into the stream processor
    conn.readIntoStream()
}
```

## Compression

For compression over socket connections, add the optional `buffer-compression` module:

```kotlin
dependencies {
    implementation("com.ditchoom:buffer-compression:<version>")
}
```

It supports Gzip and Deflate and works with any `PlatformBuffer`:

```kotlin
import com.ditchoom.buffer.compression.*

// Compress before writing: the compressed buffer is yours, and write(buffer) only borrows it.
val payload = "Hello, World!".toReadBuffer()
val compressed = compress(payload, CompressionAlgorithm.Gzip).getOrThrow()
try {
    socket.write(compressed).orReturn { return it }
} finally {
    compressed.freeIfNeeded()
}

// Decompress what you read: copy the bytes out of the block, then free both buffers.
val received = socket.read { copy() }.orReturn { return it }
try {
    val decompressed = decompress(received, CompressionAlgorithm.Gzip).getOrThrow()
    try {
        process(decompressed)
    } finally {
        decompressed.freeIfNeeded()
    }
} finally {
    received.freeIfNeeded()
}
```

This works with any socket configuration (plaintext, TLS, pooled connections).

## Allocation

For more control, allocate a socket manually and then open it:

```kotlin
val socket = ClientSocket.allocate()
socket.open(port = 80, timeout = 15.seconds, hostname = "example.com")
// ... use socket ...
socket.close()
```
