---
sidebar_position: 6
title: "Memory: who owns a buffer"
---

# Memory: who owns a buffer

Every byte that moves through a socket sits in a buffer. This page tells you, for each call, who frees that buffer:
the library or you. If you only use the first three rows of the table, you free nothing.

## The rules at a glance

| Call | Who frees | When to use it |
|------|-----------|----------------|
| `write { … }` | The library | Build a message in place. The default choice. |
| `write(segments)` | The library; it takes them over at the call | Send bytes you already hold as `ByteSegments`, such as bytes you kept from a read. |
| `write(value, encoder)` | The library | Send a typed value. |
| `queue(value, codec)` | The library | Send many small typed values. "Ok" says that our queue has it, not that it was sent: see [Sending](./sending). |
| `write(buffer)` | You | Send a buffer you own and want to reuse or keep. The library only borrows it until the call returns. |
| `read { … }`, `readEach { … }`, `read(decoder) { … }` | The library | Read bytes in place. They are valid only inside the block. |
| `Lent.copy()` | You | Keep read bytes after the block. |
| `BufferPool.io.allocate(…)` | You | A buffer from the library's I/O pool. Free it, or the pool never gets it back. |

The library frees what it owns also when a `write { }` or a `write(segments)` fails or is cancelled.

## Building a message in place

`write { }` gives you a `WriteBuffer`. The bytes are written in the socket's own memory, and the library sends and frees
that memory. If the block throws, nothing is sent and the memory is freed.

```kotlin
suspend fun buildInPlace(socket: TcpConnection): Outcome<Unit, Failure> =
    socket.write {
        writeInt(42)
        writeText("hi")
    }
```

## Sending `ByteSegments`

`ByteSegments` is a sequence of memory runs with one owner. `write(segments)` takes the segments over at the call, and the library gives their memory back once the link has taken
the bytes, whether the write succeeded, failed or was cancelled. Do not use them afterwards: a later use
throws `SegmentsGone`.

The usual source is a read that keeps its bytes with `retain()`. This forwards one read to another socket without a copy:

```kotlin
suspend fun forward(
    from: TcpConnection,
    to: TcpConnection,
): Outcome<Unit, Failure> {
    val kept: ByteSegments = from.read { retain() }.orReturn { return Outcome.failed(it) }
    return to.write(kept) // takes them over: nothing to close
}
```

If you never write them, close them: `kept.close()`.

## Sending a typed value

`write(value, encoder)` encodes the value into memory the library owns and sends it. You free nothing. The encoder runs
once, on your thread. When it throws, nothing is sent and the answer is `NotEncoded`. A codec is an encoder too.

```kotlin
suspend fun sendTyped(socket: TcpConnection): Outcome<Unit, Failure> = socket.write(Ping(7), PingEncoder)
```

## Sending a buffer you own

`write(buffer)` borrows the buffer until the call returns, then hands it back. The library never frees it, and it moves the
buffer's position past what was sent. Free it in `finally`, so a failure or a cancellation does not leak it:

```kotlin
suspend fun sendOwned(socket: TcpConnection): Outcome<Unit, Failure> {
    val buffer = BufferPool.io.allocate(4.bytes)
    try {
        buffer.writeInt(7)
        buffer.resetForRead()
        return socket.write(buffer)
    } finally {
        buffer.freeNativeMemory() // returns it to the pool
    }
}
```

Use this form when you send the same buffer more than once or need the bytes afterwards. Otherwise prefer `write { }`.

## Reading in place, and keeping a copy

A scoped read lends you the socket's own bytes. They are valid only inside the block. Read what you need there:

```kotlin
suspend fun readInPlace(socket: TcpConnection): Outcome<Int, ReadAtLeastFailed> = socket.read(atLeast = 4) { readInt() }
```

A value you return from the block, such as an `Int` or a `String`, is yours. Do not return the `Lent` itself, and do not store
it: using it after the block throws `LentAfterScope`. To keep the bytes, copy them inside the block. `copy()` gives you a
buffer you own and must free:

```kotlin
suspend fun readAndKeep(socket: TcpConnection): Outcome<PlatformBuffer, ReadAtLeastFailed> = socket.read { copy() }
// later: kept.freeIfNeeded()
```

To pass the bytes on without copying, use `retain()` as shown above.

## Pooled memory

`BufferPool.io` is the library's pool of memory for network I/O. It is native memory, cut into runs of 64 KiB from 1 MiB
slabs, and it is safe to use from any thread. Sockets and QUIC connections use it unless you set another
`bufferFactory` in `TransportConfig`.

A buffer you take from it and never free costs more than its size. Its whole 64 KiB run stays out of the pool, and so does the
slab it belongs to. On Java 17 and 21 the JVM's direct-memory limit (`-XX:MaxDirectMemorySize`) counts this memory, so a
leak ends in `OutOfMemoryError`. The garbage collector does not give a leaked run back to the pool.

Freeing twice is harmless. Using a buffer after freeing it throws instead of reading another owner's bytes.

## Streams, bodies and WebTransport

- **QUIC streams** are `ByteOut` and `ByteIn`, so every rule above holds as written. A stream's `write(buffer)` copies into
  the stream's queue and moves the position, so you still free the buffer.
- **HTTP/3 bodies** follow the borrow rule. A server's `respond(head, content)`, a request body's `write(chunk)` and a streamed response's `write`
  read your buffer in place and never free it. A response `body` is a `ByteIn`: its bytes are lent. `body.readAll(limit) { all -> }` holds every chunk for the block and releases them when it
  ends; `body.retainAll(limit)` keeps them as `KeptBytes` you close, and `kept.contiguous()` is the one copy when a library needs one buffer.
- **WebTransport streams** are `ByteOut` and `ByteIn` too: the same writes, and reads lent as on a socket.

## Common mistakes

- Allocating a buffer for `write(buffer)` and not freeing it. Use `try`/`finally`, or switch to `write { }`.
- Freeing a buffer while a write that uses it is still running in another coroutine. It is borrowed until the call returns.
- Using `ByteSegments` after `write(segments)`. They were taken over; a use throws `SegmentsGone`.
- Closing `ByteSegments` that you already wrote. It is not needed, and the handle is dead.
- Keeping the `Lent` receiver, or a view of it, past the read block. Copy first.
- Assuming the garbage collector will free pooled memory. It will not return a run to the pool.
