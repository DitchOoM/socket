---
sidebar_position: 1
title: TCP Connection
---

# TCP Connection

The `TcpConnection` interface is the primary API for connecting to remote servers. It is a `BidiStream`: a `SendStream` and a `ReceiveStream` in one, so it reads with `read { }` and writes with `write { }`.

## Connecting

`connectTcp(Dial(host, port), config)` answers an `Outcome`: the block's value, or why there is no connection (`NotOpened`,
`Untrusted`, `NoCommonProtocol`). The block form runs with the socket as its receiver and closes it when the block
returns, throws or is cancelled. For a connection that lives longer than one block, see [Allocation](#allocation).

```kotlin
val config = TransportConfig.Default.withConnectTimeout(15.seconds)
val text: Outcome<String, Failure> =
    connectTcp(Dial("example.com", 443), TlsConfig.Default, config = config) { read { readString() } }
        .orReturn { return Outcome.failed(it) }
```

The failure of `connectTcp` is only the dial's. What the block returns, here the `Outcome` of the read, is its own value.

## Reading

A read lends you the socket's own bytes, valid only inside the block. Read what you need there, or `copy()` it; see
[Memory: who owns a buffer](./memory-ownership).

```kotlin given="socket: TcpConnection, file: WriteBuffer"
// One read: wait for 4 bytes, decode them in place.
val length = socket.read(atLeast = 4) { readInt() }.orReturn { return Outcome.failed(it) }

// Keep bytes past the block: copy() gives you a buffer you own and must free.
val kept = socket.read { copy() }.orReturn { return Outcome.failed(it) }
try {
    process(kept)
} finally {
    kept.freeIfNeeded()
}

// Read until the stream ends.
val end = socket.readEach { readInto(file) }
```

### Reading it as a stream of bytes

Code written against a stream (a binary protocol that reads an int, then that many bytes, however the chunks arrived) uses the
buffer module's `SuspendingStreamProcessor`. `byteStream` refills it from the connection: each refill is one scoped read whose
bytes are kept with `retain()` and handed to the processor, so the connection's own memory moves across and is not copied (a
TLS connection's plaintext is copied once, as `retain()` says). The processor frees what it consumes; `release()` frees the rest.

```kotlin given="socket: TcpConnection, pool: BufferPool"
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.buffer.stream.builder
import com.ditchoom.transport.byteStream

val stream = socket.byteStream(StreamProcessor.builder(pool).buildSuspending())
try {
    val length = stream.readInt() // waits for 4 bytes, whichever chunks they come in
    val text = stream.readBufferScoped(length) { readText(length) }
    println(text)
} finally {
    stream.release()
}
```

A refill that finds the connection ended throws `EndOfStreamException` for a clean end, and a `TransportException` (`TransportFailure.Closed` or
`TransportFailure.Timeout`) otherwise. A processor has one reader: do not mix its reads with the connection's own `read { }`.

## One frame handler, on the connection's thread until it waits

`receiveFrames` gives your code each frame of a codec, with the connection's `reply`. The handler is a `suspend` function that
**starts on the thread that read the bytes** and runs there until it returns or really has to wait. A handler that answers
straight away (the common case) costs one call: no hand-off to a worker, and its replies leave in the pass's one send.

```kotlin skip="PingCodec and PongCodec stand for an app's own ViewCodec + FrameDetector pair; receiveFrames itself is compiled in TcpFrameHandlerTests"
// PingCodec is a ViewCodec and a FrameDetector: the value is a view of the received bytes, borrowed for the handler.
socket.receiveFrames(PingCodec) { ping, reply ->
    // Use `ping` here; copy what must outlive the handler. `send` never fails: with room it queues, without it waits.
    reply.send(Pong(ping.n), PongCodec)
}
```

- **`send` returns `Unit` and never fails.** An encoded reply (`send(value, encoder)`) and a direct write
  (`send(maxBytes) { buffer -> ... }`) go straight into the connection's reply buffer, nothing copied. Your own buffer
  (`send(bytes)`) is copied when it is small (up to 4 KiB) and written from where it is when it is larger, in one gather
  behind what is queued; `send` then returns once the socket took it, so leave it unchanged until then.
- **`send` waits only when the other side is behind**, and then the connection stops reading until it caught up. `trySend`
  never suspends: it answers `Busy` instead.
- **Reply from any dispatcher** until the handler returns: `withContext(Dispatchers.IO) { reply.send(load(ping), codec) }` is fine, and so are replies from child
  coroutines. A `send` waits for its turn; a `trySend` that comes while another thread has the queue is `Busy`.
- **The reply buffer follows the connection**: it starts at 1 KiB, grows to what the replies need and shrinks when they no longer
  do, from the buffer factory you gave the connection, up to `maxReplyBytes` (64 KiB by default). A reply bigger than that
  still goes, from memory of its own. Naming the codecs you reply with (`replies = listOf(...)`) makes one whose declared
  maximum is above the cap a refusal at `receiveFrames` (`TcpReceiving.NotReceiving.ReplyTooLarge`) instead of a surprise later.
- **A handler that waits continues where the thing it waited for finished.** If that is the connection's own thread (our own I/O,
  a timer, another link on the same loop) it continues there; if it is any other thread (a database driver, another pool) it
  continues on a worker. Frames after a waiting one wait for it, in order.
- The value is borrowed until the handler returns, also across a wait. A frame the codec says is large or costly
  (`WireSize`, `DeclaresDecodeCost`, measured rates in `DecodePolicy`) is handed to a worker, where the same handler runs, in
  order. A codec that is not a `ViewCodec` always runs on a worker.
- A handler that holds the thread longer than the config's `SlowStep` before it returns or waits is told to the observer as
  `StepHeld` at `StepSite.LoopCallback`. One that throws ends the connection (`End.Threw`), and so does a reply that could
  not be written, with that failure as the end.
- When the other side finishes sending (`End.PeerFinished`), every frame that arrived whole is handled to its end, also by a handler that waits,
  and its replies go out; then `onEnd(end)` is told. Only a reset, your own close or a reply that could not be written ends it sooner: a handler
  that waits is cancelled and `onEnd(end)` says why.
- **How long replies wait for a peer that reads nothing is the connection's `writePolicy`**: `config.withWritePolicy(Deadline.Within(30.seconds))`
  ends such a connection. The default has no limit, also for a peer that has finished sending, so set one where you do not trust the peer.
- Allocation: a handler that calls no suspend function allocates nothing per frame; one whose last call is `reply.send(...)`
  allocates nothing on a JVM server and in an R8 release build (in a debug Android build ART's JIT allocates 40 bytes a frame
  for Kotlin 2.5's tail-call wrapper). `trySend` never costs. A handler that does more after a suspend call costs one
  continuation object per frame.
- **You can read first and receive then**: read a greeting with `read(codec)`, and `receiveFrames` goes on right behind it. What earlier reads had
  taken from the socket and left is handled first. Call it after the `read`, not inside its block, which is still a read (`AlreadyReading`).
- A connection has one reader: after `receiveFrames`, `read` and a second `receiveFrames` are refused. On Apple, Node.js and
  under TLS the same handler runs on a worker for now.

## Streaming Patterns

### Persistent Streaming

Keep a connection open and process data as it arrives. `readEach` reads again and again until the connection ends and answers how it ended:

```kotlin
val tlsConfig = TlsConfig.Default
val ended: Failure =
    connectTcp(Dial("broker.example.com", 8883), tlsConfig) {
        write { writeText("SUBSCRIBE events\n") }
            .fold({ readEach { println(readString()) } }, { it })
    }.orReturn { return Outcome.failed(it) }
```

A read gives you the bytes that have arrived, which need not be a whole message. For messages with a boundary, pass a decoder: `readEach(decoder) { message -> ... }`.

### Returning a Flow

Wrap a connection in a cold Flow. The socket opens when collection starts and closes when collection ends:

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

```kotlin
// Compose with Flow operators
streamEvents("broker.example.com")
    .filter { "critical" in it }
    .take(100) // cancels the collection, and so closes the socket, after 100 events
    .collect { println(it) }
```

### Large Data with Constant Memory

Process millions of records without accumulating them. While a read block runs, nothing more is read and the peer is held
back, so a slow consumer slows the sender instead of filling memory:

```kotlin given="host: String, port: Int"
connectTcp(Dial(host, port), TlsConfig.Default) {
    readEach { process(readString()) }
}.orReturn { return Outcome.failed(it) }
```

## Writing

```kotlin given="socket: TcpConnection, value: Ping, buffer: PlatformBuffer"
// Build a message in place: the library owns the memory and frees it.
socket.write { writeInt(42); writeText("hello") }.orReturn { return Outcome.failed(it) }

// Send a typed value; nothing to free.
socket.write(value, PingEncoder).orReturn { return Outcome.failed(it) }

// Send a buffer you own: it is borrowed until the call returns, then you free it.
try {
    socket.write(buffer).orReturn { return Outcome.failed(it) }
} finally {
    buffer.freeNativeMemory()
}
```

Each call sends all of its bytes whole, and may be called from many coroutines. "Ok" says that the system has them. For many small messages there is
a faster way, `queue(value, codec)` and then `flush()`: see [Sending: write, queue and flush](./sending). See
[Memory: who owns a buffer](./memory-ownership) for which calls free for you.

### When the peer stops reading

A connection limits how many bytes it lets sit unsent in the kernel for a peer that does not read, so a stalled peer costs a bounded amount of memory and a `write` waits (suspends) instead of queueing without end. The limit follows the connection: it is twice what the peer drained per round of waiting, between 64 KiB and 4 MiB, it grows at once when the peer reads fast, shrinks an eighth a cycle, and halves at once when the peer made no progress for a whole round trip. A fast reader is never held back, and nothing here depends on how fast the machine is.

| Platform | What it does |
|---|---|
| JVM on Linux and Android | the kernel enforces it (`TCP_NOTSENT_LOWAT`) |
| JVM on macOS | the connection keeps a byte allowance, refreshed from the kernel's own count |
| Apple Network.framework, Node.js, Windows | today's behaviour; the observer is told once that no limit applies (`UnsentLimitUnavailable`) |

On the JVM the limit needs the `tcp-natives-<host>` artifact (or `tcp-natives-all`) at runtime; without it the connection behaves as it did before and says so once. An observer at Debug is told when the limit moves (`UnsentLimitMoved`) and when a write starts waiting on it (`UnsentWait`); the `Ended` totals carry the peak unsent bytes.

## Buffer Factory

The config's `bufferFactory` controls how the socket's read and write buffers are allocated. The default is `BufferPool.io`, which provides native memory with explicit cleanup, required for I/O paths that need `nativeAddress` (TLS handler, NIO channels, epoll sockets).

```kotlin
val config = TransportConfig.Default.withBufferFactory(BufferFactory.deterministic())
```

## Connection State

```kotlin given="socket: TcpConnection"
when (val life = socket.life()) {
    TcpConnectionLife.Open -> println("open")
    is TcpConnectionLife.Ended -> println("ended: ${life.end}")
}
when (val local = socket.ends.local) {
    is ConnectionPort.Known -> println("from port ${local.port}")
    ConnectionPort.Unknown -> println("the system did not say")
}
```

`ends.remote` answers the same for the peer's side. A `TcpConnection` exists only once it is open, so `ends` and `tls` are known
when you get it; `life()` says whether it is still open.

`life()` says what this side knows now. A peer that went away without a word is found by a read or a write, not by asking; and a peer's FIN ends only
its own direction, so the connection stays open until you close it.

## Counting what a connection moved

A connection that an observer watches counts what it moved, and `stats()` reads those counts when you ask: from any thread, the main thread included, without suspending. Nothing is pushed to you and nothing is counted for a connection nobody watches, so it answers `LinkStats.NotCounted` (not zero: there is no answer) and costs nothing. The counts are the ones the connection's `Ended` fact carries as its totals, and they stay readable after it ended.

```kotlin top
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.tcp.LinkStats
import com.ditchoom.tcp.Tcp

@OptIn(ExperimentalSansIoApi::class)
suspend fun countedRoundTrip(host: String, port: Int): String? {
    // One observe call chooses what is seen (every layer at Info, TCP at Debug) and where it goes.
    val config = TransportConfig.Default.observe(AllLayers.Info + Tcp.Debug, Observer { fact -> println(fact) })
    var counts: LinkStats = LinkStats.NotCounted
    connectTcp(Dial(host, port), TlsConfig.Default, config = config) {
        counts = stats()
    }
    return when (val read = counts) {
        is LinkStats.Counted -> "in ${read.bytesIn} out ${read.bytesOut} over ${read.reads} reads and ${read.writes} writes"
        LinkStats.NotCounted -> null
    }
}
```

`bytesIn` and `bytesOut` are application bytes (after TLS), as `Ended.totals` reports them; QUIC's `QuicConnection.stats()` answers `QuicStatsRead`, whose bytes are UDP payload bytes. Figures only the kernel knows, such as bytes still unsent in its queue, are not part of `LinkStats`.

## Closing

```kotlin given="socket: TcpConnection"
val report = socket.close(within = 5.seconds)
```

`close(within)` waits, at most that long, until everything written is delivered or the connection is over, and answers a `ShutdownReport`:
`ShutdownReport.Clean`, or `Incomplete` with what was left undelivered. `Clean` has two leaves: `Clean.Confirmed` (the engine saw every byte arrive) and
`Clean.HandedOver(connections)` (everything was sent and nothing is known to be missing, but the arrival cannot be seen). An engine that cannot tell what arrived
(JVM, Android and Node see no acknowledgement counter) answers `HandedOver(1)` for a close that found nothing missing, never `Confirmed`.
What a normal close says, for each transport and platform:

| What ends | Platform | A normal close says | The fact it rests on |
|---|---|---|---|
| TCP connection (and TLS over it) | JVM, Android, Node.js, Apple | `Clean.HandedOver(1)` | the system gives no acknowledgement counter (Network.framework shows only what it still holds, a floor), so nobody sees the last bytes arrive |
| TCP connection (and TLS over it) | Linux native | `Clean.Confirmed` while the counter reads, else `Clean.HandedOver(1)` | the kernel's own unacknowledged-byte count (`SIOCOUTQ`), read after the goodbye: the peer's system has the bytes, which is not the peer's application having read them |
| TCP listener | every platform | `Clean.Confirmed` | it sends no byte of its own |
| UDP link or channel | every platform | `Clean.Confirmed` if it sent nothing, else `Clean.HandedOver(1)` | UDP has no acknowledgement: a datagram handed to the system is never seen arriving |
| UDP loops (`DatagramLoops.close`) | every platform | `Clean.HandedOver(n)` once `n` machines were hosted, else `Clean.Confirmed` | what the machines' links sent is not seen from the loops |
| QUIC connection | every platform | `Clean.Confirmed` | every stream byte is acknowledged (`written - acked` is nothing); an end whose stream accounts could not be read out says `Clean.HandedOver(1)` |
| QUIC listener | every platform | `Clean.Confirmed` | it holds no stream data; each connection it accepted has its own report |
| HTTP/1.1, HTTP/2, HTTP/3 client, connection and server | every platform | `Clean.Confirmed` | every request got its answer, which is the peer's proof that it arrived; a request without one is an `Incomplete` entry |
| WebTransport session | native (HTTP/3) | `Clean.HandedOver(1)` | the bytes of its streams are counted by its connection's report, not by the session's close |
| WebTransport session | browser | `Clean.HandedOver(1)` | the browser's API shows no acknowledgement, only that `closed` settled |
| An owner of many (`ConnectionScope`) | every platform | `Clean.Confirmed` if every connection said so, else `Clean.HandedOver(n)` for the `n` that could not say | it adds what its connections answered; one `Incomplete` makes it `Incomplete` |

`Clean` means nothing is known to be missing; `Confirmed` says the end saw it arrive, `HandedOver` says it was sent and arrival cannot be seen here. `Incomplete` says something is missing, and lists it. There is no way to ask beforehand which one an engine will answer: on Linux it can differ per close. Match `is ShutdownReport.Clean` for "nothing missing" and the leaf only where how sure matters.

A peer that reset the connection, or a connection that broke, while the close waited is always `Incomplete` with `UnfinishedWhy.PeerGone(end)` carrying the typed end,
also when nothing of ours was left to send (the entry then says `notSent = 0`). `Duration.INFINITE` sets no limit: a peer that is alive but does not read can hold it for as long as it likes, and
cancelling the coroutine that waits (the goodbye then finishes in the background) or `abort()` is the way out. A `within` of zero or less cuts
at once, as `abort()` does. `abort()` during a wait ends it, and that close reports it was cut; a second `close` while one waits gets the same report.
A block's end, a cancelled block and a server's stop end the connection the same way with a ten second limit, in the background. Everything already written still goes out, under the connection's own write
policy. Over TLS (JVM on every OS, Windows included, and Android) the close then sends `close_notify`, so the peer can tell a finished stream
from a cut one, and the connection ends. The `close_notify` itself may take as long as the write policy allows, at most five
seconds. After the last byte (and the `close_notify`) the connection ends its output (the FIN), and the connection's loop then
reads and drops what the peer still sends until the peer's own end, or until that same five seconds pass, and only then closes
the socket: closing with bytes unread would reset the connection, and a reset lets the peer's stack throw away data it has not
read yet. No thread is held while it waits. `abort()` resets at once and sends
nothing more, and a write that was cancelled half way is never followed by a `close_notify`: the peer sees a cut. On Node.js the reset
is the TCP socket's own (`resetAndDestroy()`); Node refuses it on a TLS socket, so a TLS connection keeps the TCP socket beneath it (the
client makes it and hands it to `tls.connect`, a server pairs it with the accepted TLS socket) and resets that one. A Node without
`resetAndDestroy()` (before 18.3) only destroys the socket, which the peer sees as an end. After the library's own end was sent (a `close(within)`
still being sent or sent) the socket is destroyed and the system decides whether a reset still follows. A TLS connection
that observes tells a `Goodbye` fact (`Sent`, `AlreadySent`, `Cut`, `Aborted`, `PeerGone` or `LimitReached`) before its `Ended`.

Or use the block form for automatic cleanup:

```kotlin given="host: String, port: Int"
val result: Outcome<String, Failure> =
    connectTcp(Dial(host, port), TlsConfig.Default) {
        write { writeText("request") }
            .fold({ read { readString() } }, { Outcome.failed(it) })
    }.orReturn { return Outcome.failed(it) } // socket closed when the block returns
```

## Compression

For compression over socket connections, add the optional `buffer-compression` module:

```kotlin skip="Gradle build script"
dependencies {
    implementation("com.ditchoom:buffer-compression:<version>")
}
```

It supports Gzip and Deflate and works with any `PlatformBuffer`:

```kotlin given="socket: TcpConnection"
import com.ditchoom.buffer.compression.*

// Compress before writing: the compressed buffer is yours, and write(buffer) only borrows it.
val payload = "Hello, World!".toReadBuffer()
val compressed = compress(payload, CompressionAlgorithm.Gzip).getOrThrow()
try {
    socket.write(compressed).orReturn { return Outcome.failed(it) }
} finally {
    compressed.freeIfNeeded()
}

// Decompress what you read: copy the bytes out of the block, then free both buffers.
val received = socket.read { copy() }.orReturn { return Outcome.failed(it) }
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

This works with any socket configuration (plaintext or TLS).

## Allocation

For more control, open the connection on an owner without a block. The owner ends it with the rest of the group; you can also end it yourself:

```kotlin
connectionScope {
    val socket = connectTcp(Dial("example.com", 443), TlsConfig.Default).orReturn { return@connectionScope Outcome.failed(it) }
    // ... use socket ...
    socket.close(within = 5.seconds)   // optional: the owner's end does it too, and this one waits and reports
}
```
