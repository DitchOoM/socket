---
sidebar_position: 1
title: Client Socket
---

# Client Socket

The `ClientSocket` interface is the primary API for connecting to remote servers. It extends `Reader` and `Writer`.

## Connecting

`ClientSocket.connect(host, port, config)` answers an `Outcome`: the socket, or why there is none (`Unreachable`,
`Untrusted`, `NoCommonProtocol`). The block form runs with the socket as its receiver and closes it when the block
returns, throws or is cancelled; the long-lived form answers the socket, yours to close.

```kotlin
val config = TransportConfig.Default.withConnectTimeout(15.seconds)
val socket = ClientSocket.connect("example.com", 80, config).orReturn { return it }

val text = ClientSocket.connect("example.com", 80, config) { readString() }.orReturn { return it }
```

## Reading

```kotlin
// Read raw bytes as a PlatformBuffer
val buffer = socket.read()
buffer.resetForRead()

// Read as a string (UTF-8 default)
val text = socket.readString()

// Stream reads as a Flow
socket.readFlow().collect { buffer ->
    buffer.resetForRead()
    // process buffer
}

// Stream string reads
socket.readFlowString().collect { value ->
    // process string
}

// Stream complete lines (handles \n and \r\n, splits across chunks)
socket.readFlowLines().collect { line ->
    // process line
}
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
// Write a buffer
val bytesWritten = socket.write(buffer)

// Write a string (UTF-8 default)
val bytesWritten = socket.writeString("Hello, server!")

// Write multiple buffers at once (scatter-gather I/O)
val totalWritten = socket.writeGathered(listOf(headerBuffer, payloadBuffer))
```

The `writeGathered()` method writes multiple buffers in a single operation. On platforms that support it (e.g., `GatheringByteChannel` on JVM NIO, `writev` on Linux), this maps to true scatter-gather I/O for better performance. On other platforms it falls back to sequential writes.

## Buffer Factory

`ClientSocket` exposes a `bufferFactory` property that controls how internal read buffers are allocated. The default is `BufferFactory.deterministic()`, which provides native memory with explicit cleanup -- required for I/O paths that need `nativeAddress` (TLS handler, NIO channels, io_uring).

```kotlin
val socket = ClientSocket.connect("example.com", 80).orReturn { return it }

// Check the default factory (deterministic for I/O paths)
println(socket.bufferFactory) // BufferFactory.deterministic()

// Override with a custom factory before first read
socket.bufferFactory = BufferFactory.Default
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

// Compress before writing
val payload = "Hello, World!".toReadBuffer()
val compressed = compress(payload, CompressionAlgorithm.Gzip).getOrThrow()
socket.write(compressed)

// Decompress after reading
val received = socket.read()
received.resetForRead()
val decompressed = decompress(received, CompressionAlgorithm.Gzip).getOrThrow()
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
