---
sidebar_position: 2
title: Connections & Streams
---

# Connections & Streams

A QUIC connection is a multiplexing fabric: you open as many streams as you need over it, and each
stream is an independent, ordered, reliable byte channel. The connection also carries unreliable
datagrams. No outcome of a connect, open, read or write is an exception: each answers a typed result
you `fold` or `when` over.

## Client

`connectQuic` opens a connection and answers a `QuicConnect`: `Connected` once the handshake
completed, or `Refused` / `Failed` with why there is none. The block form runs your block on the
connection and closes it when the block returns:

```kotlin
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.use
import com.ditchoom.socket.quic.*

val connected = connectQuic("example.com", 443, QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3))) { connection ->
    connection.openStream { stream ->
        // Write: the queue holds a copy, so you keep `out` and free it. Allocate from the connection's
        // `bufferFactory` and let `use { }` free it on every exit path.
        connection.bufferFactory.allocate(11).use { out ->
            out.writeString("hello quic!", Charset.UTF8)
            out.resetForRead()
            stream.send.write(out, SendEnd.Finish) // the bytes and our FIN, in one packet when they fit
        }

        // Read the response. The scoped read gives the block the bytes and releases the buffer on
        // every exit path, so the free is not yours to remember.
        stream.receive.read { it.readString(it.remaining(), Charset.UTF8) }
            .fold({ text -> text }, { noData -> "no response: $noData" })
    }
}
when (connected) {
    is QuicConnect.Connected -> println(connected.value) // the block's value: StreamOpen<String>
    is QuicConnect.Refused -> println("not opened: ${connected.refusal}")
    is QuicConnect.Failed -> println("handshake failed: ${connected.end}")
}
```

Without a block, `connectQuic(host, port, options)` answers the `QuicConnection` itself; close it with
`connection.close()`.

## Server

`serveQuic` binds a UDP socket and answers a `QuicServe`: `Serving` with the `QuicListener`, or
`Refused` / `Failed` with why nothing is served. Pass `port = 0` for an OS-assigned ephemeral port
(read it back from `listener.port`). The block form closes the listener when the block returns.

```kotlin
serveQuic(
    tls = QuicTlsConfig(certChainPath = "cert.pem", privKeyPath = "key.pem"),
    options = QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3)),
    port = 4433,
) { listener ->
    // One handler per connection, placed by the library; returns once the listener is closed.
    listener.handleConnections { connection ->
        // One handler per peer-opened stream; returns how the connection ended.
        connection.handleStreams { incoming ->
            if (incoming is QuicStream) {
                // Echo, leak-free: `write` copies out of the buffer, and the read releases it on the way out.
                incoming.receive.read { bytes -> incoming.send.write(bytes) }
            }
        }
    }
}
```

`listener.accept()` is the other way to take connections, one at a time: use `accept()` or
`handleConnections`, not both.

**Stateless resets (RFC 9000 §10.3).** The server gives every connection id it issues a reset token, derived from the id
under a secret key the server draws for itself and never exposes. When a packet arrives for an id the server no longer
holds, it answers with a stateless reset: a short random packet ending in that id's token, always smaller than the
packet it answers, so it amplifies nothing and two endpoints cannot loop. A client that receives one ends at once with
`QuicConnectionEnd.Network.NoErrorRecorded`, rather than waiting out its idle timeout. The key lives only as long as the
server, so a restarted server can't reset the clients of the one it replaced.

## Streams

A stream has independent send and receive sides, `QuicStream.send` and `QuicStream.receive`. The
methods map directly onto QUIC frames:

| Call | Effect |
|------|--------|
| `send.write(buffer)` | Send every remaining byte, in pieces as room appears, suspending while the send queue is full. `buffer` is read in place and never moved; you keep it. `end = SendEnd.Finish` sends our FIN after them. |
| `send.trySend(buffer)` | Queue all of `buffer` or none and return at once, never suspending; `buffer` is never moved. |
| `send.trySend(value, encoder)` / `send.send(value, encoder)` | Encode a value on your thread and queue all of it or none: at once, or waiting for room. `Bytes` is the encoder of raw bytes. |
| `send.write(buffer, SendEnd.Finish)` / `send.finish()` | Send, then half-close the **send** side only (FIN). The receive side stays open: the request/response pattern. |
| `send.reset(code)` | Abandon the send side (`RESET_STREAM`) with an application error code. |
| `receive.read { bytes -> … }` | Run your block on the next chunk. Answers `ScopedRead`: your block's value, or why there was no data (`PeerFinished`, `PeerReset`, `ConnectionEnded`, `DeadlinePassed`). |
| `receive.readEach { bytes -> … }` | Run your block on every chunk until there is no more data, and answer why. |
| `receive.receive(decoder, framing, maxFrameBytes) { value -> … }` | Wait for the next whole frame, decode it in place, and run your block on the value. `receive(codec, maxFrameBytes)` answers an owned value. |
| `receive.stop(code)` | Stop reading and tell the peer to stop sending (`STOP_SENDING`). |

A write or send that did not go answers why, grouped by what you do next: `Gone` (stop: `Finished`, `PeerStopped`,
`ConnectionEnded`, a write's `DeadlinePassed`), `NotNow` (wait or retry: `SenderBusy`, `WindowFull`, a datagram's
`QueueFull`) or `NeverThis` (`TooLarge`: split the value). Each reason is one type shared by `StreamWrite`, `StreamSend`
and `DatagramSend`, so a `when` branches on the group (`is Gone`) or on the case. A `Gone` write ends the send side:
every later write answers the same at once, so you may write without looking and read `finish()`'s answer.

A value is atomic: it is queued whole or not at all. One whose encoding needs more than a stream takes for one value
(1 MiB) answers `NeverThis.TooLarge(neededBytes, maxBytes)`, queues nothing and leaves the send side open. Your encoder runs once, on
your thread, and must not suspend or block; what it throws is rethrown unchanged, with nothing queued.

A frame is held in one piece up to `maxFrameBytes`. A frame over it, one whose size the framing cannot tell, or one the
decoder throws on answers `ScopedRead.Broken` with its `QuicFrameFailure`, and the stream is stopped; a stream finished
inside a frame answers `Broken(Truncated)`. Frames and `read`/`readKeeping` take turns on one stream: the bytes after a
frame stay for the next read.

A send side has one sender at a time. `write`, `send`, `finish`, `trySend`, `tryFinish` and a `WindowFull.awaitRoom`
hold it until they return, a write waiting for room included. A call made while another holds it does not wait: it
sends nothing and answers `NotNow.SenderBusy`, which ends nothing.
`reset` is never refused.

Each stream carries an `id: QuicStreamId` whose bits tell you `isClientInitiated` /
`isServerInitiated` and `isBidirectional` / `isUnidirectional` (RFC 9000 §2.1).

### Unidirectional streams

`connection.openSendStream()` opens a stream this side only sends on. By convention you write a
stream-type prefix as the first bytes, then `finish()` sends the FIN. A peer-opened unidirectional
stream reaches `handleStreams` as a `QuicReceiveStream`.

## Datagrams (RFC 9221)

Unreliable datagrams are off by default: enable them by setting `QuicOptions.datagrams` to `DatagramSupport.Enabled`. Each whole
buffer is one datagram; there is no retransmission, and a datagram larger than the path allows is
refused.

```kotlin
val opts = QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3), datagrams = DatagramSupport.Enabled())

connectQuic("example.com", 443, opts) { connection ->
    // Send: never suspends and never throws; the answer says whether it was queued.
    connection.bufferFactory.allocate(4).use { dgram ->
        dgram.writeString("ping", Charset.UTF8)
        dgram.resetForRead()
        connection.datagrams.send(dgram)
    }

    // Receive: your block sees each datagram in place, valid only during the call.
    connection.datagrams.receiveEach { dgram -> println(dgram.readString(dgram.remaining(), Charset.UTF8)) }
}
```

`datagrams.send(value, encoder)` encodes a value as one datagram on your thread. A value larger than a datagram carries
answers `NeverThis.TooLarge(neededBytes, maxBytes)`; no refusal is an exception, and what your encoder throws
is rethrown unchanged. `datagrams.receiveEach(decoder) { value -> … }` decodes each datagram in place.

`datagrams.receive { batch -> … }` hands your block every datagram the connection holds at once.

## Buffers: `BufferFactory.network()`

Closing a stream is about *promptness*: a connection's open streams are reset or completed when its
block ends (see [the overview](./intro#who-closes-what)). The thing you must not drop is a **buffer**:
it isn't owned by the connection. Allocate it inside `use { }`.

Allocate from the connection's `bufferFactory`, not a global. Every QUIC backend hands buffer
addresses straight to native code (quiche over FFM/JNI on JVM/Android, quiche cinterop on Linux and
Apple), so the buffers handed to the datagram queue must be **native memory**. `bufferFactory`
defaults to `BufferFactory.network()`, the factory that guarantees this on every platform:

```kotlin
import com.ditchoom.socket.quic.network

// The QUIC default: what `QuicConnection.bufferFactory` returns unless you override it.
val factory = BufferFactory.network()
```

To override, pass `TransportConfig(bufferFactory = …)` to `connectQuic`. Whatever the connection ends
up with is what `connection.bufferFactory` reports, so `connection.bufferFactory.allocate(n).use { }`
always matches the connection.

A buffer without native memory fails **by type**, before anything is enqueued, with a
`QuicNativeMemoryRequiredException` (an `IllegalArgumentException`: a call-site bug, not a peer
event) whose message names the buffer, where it was headed, and where to allocate from. The
connection is unaffected; a correctly allocated write can follow. A heap buffer only *looks* like a
platform detail: the JVM's `BufferFactory.Default` allocates direct memory, Linux Kotlin/Native's
allocates a managed `ByteArray`, and `BufferFactory.managed()` is heap everywhere, JVM included.

## Server Certificate Trust

With `verifyPeer = true` (the default) a client validates the server's chain against the platform's
anchors: the JVM trust store (`cacerts`, or `AndroidCAStore` on Android), the system CA bundle on
Linux, `/etc/ssl/cert.pem` on macOS. On **iOS, tvOS and watchOS** the device's own trust store decides,
through Security.framework (`SecTrustEvaluateWithError` with an SSL policy for the server name), so
roots installed by MDM or the user, OS revocation and certificate-transparency policy all apply.
`QuicOptions.appleTrustSource = AppleTrustSource.BundledMozillaRoots` swaps that for the Mozilla root
set compiled into the library. `trustedCaCertificatesPem` pins private anchors on every platform.

For a rule of your own, such as pinning a key or requiring an intermediate, add a `ServerCertVerifier`
to `serverCertVerifiers`. Each receives the server's **whole** chain (DER, leaf first) once the
handshake completes and before your block runs, and answers with a typed verdict:

```kotlin
val options = QuicOptions(
    applicationProtocols = listOf(ApplicationProtocol.H3),
    serverCertVerifiers = listOf(
        ServerCertVerifier { chain ->
            if (spkiOf(chain.leaf) in myPins) ServerCertVerdict.Trusted
            else ServerCertVerdict.Rejected("leaf key not pinned")
        },
    ),
)
```

Verifiers are **additive**. With `verifyPeer` on, they are consulted only for a chain the platform
already accepted, so they can narrow trust but never widen it. The first rejection ends the
connect as `QuicConnect.Failed` with `QuicConnectionEnd.Refused.ServerCertificate`, whose `refusal`
says why, and the server is told with the TLS alert the refusal calls for; the connection is never
handed to your block, so no application data is sent. A resumed connection's trust was settled by the connection that issued its ticket.

## Error Handling

A connect, an open, a read, a write and a datagram send answer a typed result rather than throw:
`QuicConnect`, `StreamOpen`, `ScopedRead`, `StreamWrite`, `DatagramSend`. A result that ends because
the connection did carries the `QuicConnectionEnd` it ended with, a sealed type grouped by who or what ended it:
`ByASide` (`ByLocal`, `ByPeerApplication`, `ByPeerTransport`), `TimedOut` (`Idle`, `Handshake`), `Network` (`Lost`,
`LocalAddressGone`, `NoUsablePath`, `SocketFailed`, `NoErrorRecorded`), `Refused` (`AccessDenied`, `ServerCertificate`,
`EarlyData`, `HandshakeSend`), `OurFailure` (`Loop`, `Caller`, `Processing`, `LoopStopped`) and `Lifecycle` (`Released`,
`ServerClosed`, `ServerClosedUnsettled`, `NeverSent`). `when` over a group or a case; `end.quicError` is its error code
alone, and `end.describe()` a log line. A connect or serve refused before any socket opened answers a `QuicRefusal`:
an `Option` out of range, what this `Platform` lacks, or a resource already `InUse`.
A connect whose timeout passes before its handshake sent anything ends `Lifecycle.NeverSent`, not `TimedOut.Handshake`: its
`waited` says how long it waited, and its `held` the step that still held it, such as `SetupQueued(queued)` when it was
still queued behind other connects' setups.
`connection.awaitEnd()` suspends until the connection has ended and answers the same.

Exceptions are for a call-site bug or a failure the library did not name:

- **`QuicCloseException`** (a `SocketClosedException`): an operation was made on a connection that
  had ended. `end` is how it ended and `circumstance` what this side was doing.
- **`QuicNativeMemoryRequiredException`** (an `IllegalArgumentException`): **your** write handed the
  connection a buffer without native memory. Not a peer event: nothing was sent, the stream is
  untouched; fix the allocation (see [Buffers](#buffers-bufferfactorynetwork)). `target` says whether
  it was a stream write or a datagram send.
- **`QuicStreamClosedException`**: a read on a stream this side stopped or closed. A write after this side finished the
  direction is a value, `Gone.Finished`.

```kotlin
when (val written = stream.send.write(buf)) {
    StreamWrite.Written -> Unit
    is NeverThis.TooLarge -> { /* split the value: written.maxBytes is the most one takes */ }
    NotNow.SenderBusy -> { /* another call sends on this stream; nothing was sent */ }
    is Gone.ConnectionEnded -> { /* written.end: how the connection ended */ }
    is Gone -> { /* Finished, PeerStopped or DeadlinePassed: stop sending */ }
}
```

## Next Steps

- [HTTP/3 & WebTransport](../http3/intro) — protocols built on this stream model
