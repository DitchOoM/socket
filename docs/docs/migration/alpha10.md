---
sidebar_position: 0
title: Migrating from 5.0.0-alpha09 to 5.0.0-alpha10
---

# Migrating from 5.0.0-alpha09 to 5.0.0-alpha10

alpha10 changes seven things you can hit: whether a QUIC connection carries datagrams is an answer you read before you send, and how a UDP datagram is received and sent, how the send options and the capabilities are written, the
multicast setters, that sealed result cases and options have no `copy` or `componentN`, and the failures a socket, QUIC or WebTransport call throws. Each section shows the alpha09 code and the alpha10 code.
The compiler finds every site.

**Do you need to do anything?** Yes, if your code calls `receive()` or `send()` on a datagram channel, builds `DatagramSendOptions`, reads
`channel.capabilities`, calls `connection.datagrams.send` or `session.datagrams.send`, calls `setTimeToLive` or `setLoopbackEnabled`, or builds or reads the `message` of a socket, QUIC or WebTransport exception.

## Receiving a datagram

alpha09's `receive()` answered a `DatagramReadResult` that owned a `Datagram` and its payload buffer. alpha10 lends the datagram to a
block: it is valid until the block returns, and a receive allocates nothing. `receive()`, `DatagramReadResult` and `Datagram` are deleted.

```kotlin skip="alpha09 API: the code this page replaces"
// alpha09
when (val r = channel.receive()) {
    is DatagramReadResult.Received -> handle(r.datagram.peer, r.datagram.payload)
    is DatagramReadResult.Closed -> stop(r.reason)
}
```

```kotlin skip="needs :udp, which the docs samples do not build against"
// alpha10: one datagram
when (val r = channel.receive { datagram -> datagram.payload.readInt() }) {
    is DatagramReceipt.Received -> println(r.value)
    is DatagramReceipt.Closed -> println("closed: ${r.reason}")
}

// alpha10: a loop until the close, nothing allocated per datagram
val closed = channel.receiveEach { datagram -> println("${datagram.peer}: ${datagram.payload.readInt()}") }
println("ended: ${closed.reason}")
```

To keep a datagram past the block, `datagram.copy()` returns a buffer the garbage collector owns, and `datagram.retain()` returns
`ByteSegments` you must close. Reading it after the block throws. A second receive started while one is under way throws
`ConcurrentReceiveException`: confine receives to one coroutine.

## Sending a datagram

A UDP send used to suspend, and threw when the socket had no room. alpha10's `send` never suspends and never waits: it answers a
`DatagramSend`, either `Sent` or `Dropped` with a reason (`Full`, `TooBig`, `PathGone`, `Closed`). UDP loses datagrams anyway, so a drop is a
value you read, not a failure. The connected socket is a `Datagrams.OnePeer` (`send(payload)`), the bound one a `Datagrams.AnyPeer`
(`send(to, payload)`: the destination now comes first). Both are in `com.ditchoom.io.datagram`, with `receive` and `receiveEach`.
`maxWritableSize` is `maxPayload`, `sendBatch` and `OutboundDatagram` are deleted (a loop of sends is the batch), and the connected and
addressed channels are the one-peer and any-peer channels.

```kotlin skip="alpha09 API: the code this page replaces"
// alpha09
channel.send(payload, to = peer)
```

```kotlin skip="needs :udp, which the docs samples do not build against"
// alpha10
when (val sent = channel.send(peer, payload)) {
    DatagramSend.Sent -> Unit
    is DatagramSend.Dropped -> println("not sent: ${sent.reason}")
}
```

The caller's buffer is borrowed for the call: the socket reads it, never frees it and never keeps it, and leaves its position where it was,
so the same buffer can be sent again. A send that is refused for a reason that is not a drop (the process may not send there, the source
address is not the host's) throws `DatagramSendException` up to alpha18; from alpha19 it answers `DatagramSend.Failed`.

## Datagrams are negotiated, not assumed

On a QUIC connection, and before alpha10 a WebTransport session, `datagrams` was a `Datagrams.OnePeer` that, when the peer never agreed to datagrams,
had a `maxPayload` of zero and answered every send `Dropped.TooBig`. A caller that shrinks a datagram and retries on `TooBig` looped
forever against such a peer. A QUIC connection's `datagrams` is now a `DatagramNegotiation`, settled by the handshake: `Negotiated(datagrams)` holds the
endpoint, `NotNegotiated` holds none. A WebTransport session's `datagrams` stays the plain `Datagrams.OnePeer` (use `session.datagrams.send(payload)`
directly): a session cannot be open without datagrams, so it has no `NotNegotiated` case.

```kotlin skip="alpha09 API: the code this page replaces"
// alpha09 / early alpha10: a zero-sized endpoint when the peer carried none
connection.datagrams.send(payload)
```

```kotlin given="connection: QuicConnection, payload: ReadBuffer"
import com.ditchoom.io.datagram.DatagramNegotiation

// alpha10: read the answer first
when (val negotiation = connection.datagrams) {
    is DatagramNegotiation.Negotiated -> negotiation.datagrams.send(payload)
    DatagramNegotiation.NotNegotiated -> Unit // the peer does not carry datagrams: nothing to send on
}
```

A QUIC connection is `Negotiated` when this end set `DatagramSupport.Enabled` and the peer's transport parameters carry a
`max_datagram_frame_size` above zero (RFC 9221 section 3). A WebTransport session also needs the peer's HTTP/3
`SETTINGS_H3_DATAGRAM` (RFC 9297 section 2.1.1) and a WebTransport setting; a connection whose peer lacks one refuses the session, so
an open session always carries datagrams and its `datagrams` is the endpoint. The answer is known as soon as you hold the connection or the session, 0-RTT included: a resumed
connect's early-data block opens streams only, and the connection is handed once its handshake settled the peer's parameters.

## Typed send options

Each field of `DatagramSendOptions` is a type that says what it asks, so `-1` and `null` no longer mean "the OS default".

| alpha09 | alpha10 |
|---|---|
| `dscp = 46`, `dscp = -1` | `dscp = dscp` from `Dscp.Code.of(46)`, `Dscp.OsDefault` |
| `dontFragment = true` | `fragmentation = Fragmentation.DontFragment` (`Fragmentation.Allowed` is the default) |
| `hopLimit = 64`, `hopLimit = -1` | `hopLimit = hops` from `HopLimitPreference.Hops.of(64)`, `HopLimitPreference.OsDefault` |
| `fromLocal = address`, `fromLocal = null` | `source = SourceAddress.From(address)`, `SourceAddress.Os` |
| `ecn = EcnPreference.Ect0` | unchanged |

```kotlin skip="alpha09 API: the code this page replaces"
// alpha09
DatagramSendOptions(dscp = 46, dontFragment = true, hopLimit = 64, fromLocal = reply)
```

```kotlin skip="needs :udp, which the docs samples do not build against"
// alpha10
DatagramSendOptions.Default
    .withDscp((Dscp.Code.of(46) as Dscp.Code.Made.Ok).dscp)
    .withFragmentation(Fragmentation.DontFragment)
    .withHopLimit((HopLimitPreference.Hops.of(64) as HopLimitPreference.Hops.Made.Ok).hops)
    .withSource(SourceAddress.From(reply))
```

The multicast setters take the same kind of value: `setTimeToLive(hops)`, with the `hops` that `HopLimitPreference.Hops.of(ttl)` made, replaces `setTimeToLive(ttl)`, and
`setLoopback(MulticastLoopback.Delivered)` or `setLoopback(MulticastLoopback.Suppressed)` replaces `setLoopbackEnabled(Boolean)`.
The matching `MulticastOperation` entry is `SetLoopback`, not `SetLoopbackEnabled`.

## Capabilities are keyed

`DatagramCapabilities` was ten `Boolean` fields. It is now a keyed context: ask for a key, and the answer is a `Support` (or, for the
send buffers, a `BufferMemory`), never a bare `Boolean`.

```kotlin skip="alpha09 API: the code this page replaces"
// alpha09
if (channel.capabilities.ecnSend && channel.capabilities.requiresNativeMemoryBuffers) { ... }
```

```kotlin skip="needs :udp, which the docs samples do not build against"
// alpha10
val capabilities = channel.capabilities
if (capabilities[DatagramCapability.EcnSend] == Support.Present &&
    capabilities[DatagramCapability.SendBuffers] == BufferMemory.NativeOnly
) {
    println("stamp ECN, and send from native memory")
}
```

The keys are `EcnSend`, `EcnReceive`, `DscpSend`, `DontFragment`, `HopLimitSend`, `HopLimitReceive`, `LocalAddressReceive`,
`SourceAddressSelect`, `Multicast` (each a `Support`) and `SendBuffers` (a `BufferMemory`; `requiresNativeMemoryBuffers` became `NativeOnly`).
A test double builds one with `DatagramCapabilities { present(DatagramCapability.EcnSend) }`.

## No `copy` on results, no data classes for options

A public case of a sealed result with fields (an `Ended`, a `Refused`, a trace fact) was a `data class`. It is now a final class whose
`equals`, `hashCode` and `toString` are generated over its properties (the Poko compiler plugin, with our own source-retention
`@Value` marker, so nothing of Poko reaches your classpath) and that has **no `copy` and no `componentN`**: a field added later is a
new constructor, and `componentN` never reorders under you. Read a property by name; to change one, call the constructor. A case
without fields is still a `data object`. A stream is a handle: `WebTransportStream` and `WebTransportReceiveStream` compare by identity.

```kotlin skip="alpha09 API: the code this page replaces"
// alpha09
val (send, receive) = stream as WebTransportStream
val later = event.copy(at = event.at + delay)
```

```kotlin skip="needs :trace and :http3, which the docs samples do not build against"
// alpha10
val pair = stream as WebTransportStream
val send = pair.send
val receive = pair.receive
val later = TraceEvent.DgramOut(at = event.at + delay, len = event.len, path = event.path, payloadHex = event.payloadHex)
```

Options and configuration types are never data classes either: a private constructor, a `Default` or an `of(...)`, and `with` functions.

| alpha09 | alpha10 |
|---|---|
| `QuicTlsConfig(chain, key)` | `QuicTlsConfig.of(chain, key)` |
| `QuicTlsConfig(chain, key, sessionTicketKeys = keys)` | `QuicTlsConfig.of(chain, key).withSessionTicketKeys(keys)` |
| `DatagramOptions()` | `DatagramOptions.Default` |
| `DatagramOptions(sendQueueLen = 16, overflow = o)` | `DatagramOptions.Default.withSendQueueLen(16).withOverflow(o)` |
| `WebTransportOptions(allowPooling = true)` | `WebTransportOptions.Default.withAllowPooling(true)` |
| `options.copy(sendQueueLen = 16)` | `options.withSendQueueLen(16)` |
| `FlowControl(initialMaxData = x)` | `FlowControl.Default.withInitialMaxData(x)` |
| `QuicAbortCodes(writeCut = c)` | `QuicAbortCodes.Default.withWriteCut(c)` |
| `WebTransportLimits(sessions = 4u)` | `WebTransportLimits.Default.withSessions(4u)` |
| `flowControl.copy(...)` | the `with` functions of `FlowControl` |
| `FlowControl.Default.withMaxStreamWindow(size)` | `withMaxStreamWindow((FlowWindow.of(size) as FlowWindow.Made.Ok).window)`: `of` answers `Made.NotPositive` for a size of zero, so no exception |
| `QuicOptions(...)`, `options.copy(...)` | `QuicOptions.Default` and its `with` functions; since alpha19 `QuicClientOptions.Default` or `QuicServerOptions.Default` |
| `QuicTraceCapture(sink = s)`, `QuicTraceCapture(sinkFor = f)`, `QuicTraceCapture(captureFor = c, qlog = q)` | `QuicTraceCapture.sharing(s)`, `.perConnection(f)`, `.minting(c, q)` |
| `QuicTraceCapture(..., recordNetworkObservations = true)` | `.withNetworkObservations(NetworkObservations.Recorded)` |
| `TlsConfig.copy(...)`, `TlsServerConfig.copy(...)` | the `with` functions they already had |

## Typed failures

The message-`String` constructors of the socket exceptions are gone. Each exception carries the typed fact, and `message` is derived
from it when you read it. To handle one, read the fact; do not parse the text. A platform's own words travel in a `PlatformDetail`
(`PlatformDetail.None` or `PlatformDetail.of(text)`), never in the message.

| Exception | alpha09 | alpha10 |
|---|---|---|
| `SocketClosedException.General` | `General("Socket is closed")` | `General(fault = ClosedFault.Closed)`; the fault is `Closed`, `ClosedDuring(operation)`, `NotConnected`, `LoopStopped`, `WriteCancelledInFlight`, `WriteFinished`, `ClosedAfterTransmissionError`, `Answered(failure)` or `Platform(detail)` |
| `SocketClosedException.ConnectionReset`, `BrokenPipe` | `ConnectionReset("reset by peer")` | `ConnectionReset(platform = PlatformDetail.of(text))`; the default is `PlatformDetail.None` |
| `SocketConnectionException` (`Refused`, `NetworkUnreachable`, `HostUnreachable`, `Other`) | `Other("text")` | `Other(...)` with `platform: PlatformDetail`; the text is `platform`, the reason is the subclass |
| `SocketTimeoutException` | `SocketTimeoutException("text", localStall)` | `SocketTimeoutException(TimeoutContext.Platform(PlatformDetail.of("text")), localStall)`; read `context` |
| `SocketIOException` | `SocketIOException("text")` | `SocketIOException(IoFault.Unmapped(site, code, PlatformDetail.of("text")))`; the other faults are `ConnectCancelled`, `SendAllocationFailed`, `NoEphemeralPort`, `BufferNotAddressable`, `PortUnavailable`, `InvalidAddress`, `ConnectionNotCreated`, `ListenerNotConfigured` and `StreamFailed` |
| `SocketResourceException` | `SocketResourceException(reason, "text")` | `SocketResourceException(reason, PlatformDetail.of("text"))` |
| `SSLHandshakeFailedException`, `SSLProtocolException` | `...("text")` | `...(TlsFault.Platform(PlatformDetail.of("text")))`; read `fault` (`IoFailed`, `HandshakeTimedOut`, `SetupFailed`, `TrustStoreNotLoaded`, ...) |

| Failure | alpha09 | alpha10 |
|---|---|---|
| `ECONNABORTED` at a connect (Linux, Android, JVM, Node; not Windows) | `Closed.ConnectionReset` | `Connect.LinkLost(dialed, LossKind.DestroyedByOs)` |
| Apple defunct socket (`EBADF`) at a connect | `IoFault.Platform` | `Connect.LinkLost(dialed, LossKind.DestroyedByOs)` |
| `LinkLost` and `Connect.LinkLost` `cause` | `Network` for every kind | derived from the kind: `DestroyedByOs` is `Local`, every other kind `Network` (a `when` on `cause` sees `Local` for an OS-destroyed socket) |
| `NetworkAccess.RemotePolicy`, `NetworkAccess.InterfaceRestricted` | added and removed inside alpha10 (nothing produced them): not in alpha09 | do not exist; `AccessDenied.cause` is always `Cause.Local`, and a `when` over `NetworkAccess` has no arm for either |

```kotlin skip="alpha09 API: the code this page replaces"
// alpha09
catch (e: SocketClosedException.General) { if (e.message == "Socket is closed") reconnect() }
```

```kotlin skip="alpha09 API: SocketClosedException is gone later in alpha10, see the failure tree below"
// alpha10
when (val fault = e.fault) {
    ClosedFault.Closed -> println("closed before the call")
    is ClosedFault.ClosedDuring -> println("closed during ${fault.operation}")
    else -> println(fault.describe())
}
```

**Multicast** (`MulticastException`, sealed): `JoinFailed` and `LeaveFailed` carry the `group`, the `networkInterface` and a
`MulticastFault` (`Rejected(detail)` and the other arms) instead of text; `OptionFailed(operation: MulticastOperation, detail: PlatformDetail)`
replaces `OptionFailed("setTimeToLive(8)", "text")`; `ChannelClosed(operation)` names the operation the closed channel refused.

**QUIC:** `QuicStreamException` carries `streamId: QuicStreamId` where it carried a `Long`; `QuicNativeMemoryRequiredException` carries the
`RejectedBuffer` that was refused (`ManagedHeap` or `NoNativeAddress`); the key-generation, signing and PEM-writing failures carry a
`PlatformDetail` where they carried a `String`.

**WebTransport:** `WebTransportFailure.SessionError` is now `PlatformFailed` or the arm that names the failure (`ConnectionEnded`, `SessionEnded`,
`SessionLimitReached`, ...); `WebTransportFailure.TlsHandshake` is `TlsBadCertificate` or `TlsHandshakeFailed`.

Every removed name has a row in [`5.0-reorg.tsv`](https://github.com/DitchOoM/socket/blob/main/docs/migration/5.0-reorg.tsv), which
`scripts/reorg/migrate-consumer.py` reads.

### Catch-all failure leaves are gone

`IoFault.Platform` and `Timeout.Platform` no longer exist. Every code that produced them maps to a leaf the platform's error table names,
or to `IoFault.Unmapped(site, code, platform)` with the code kept raw (`Cause.Unknown`, `NotAsIs`). Windows messages that are not in the JDK's
fixed table are `Unmapped` too. The error-map rows are in the [error handling guide](../core-concepts/error-handling.md).

| Failure | alpha09 / earlier alpha10 | alpha10 |
|---|---|---|
| A connect the system's TCP gave up on (`ETIMEDOUT`, `ConnectException` "timed out", Node `ETIMEDOUT`, Apple 60) | `Timeout.Platform` | `Connect.OsTimedOut(dialed)` (`NeverOpened`, `Network`, `Transient`); `Timeout.Connect` stays the deadline you set |
| `EADDRNOTAVAIL` at a connect | `IoFault.Platform` | `Connect.NoLocalPort(dialed)` (`NeverOpened`, `Local`, `Transient`) |
| `EADDRINUSE` at a bind or listen | `IoFault.Platform` (message only) | `Listen.AddressInUse(port)` (`NeverOpened`, `Local`, `Transient`) |
| `EADDRNOTAVAIL` at a bind | `IoFault.Platform` | `Listen.AddressNotLocal` (`NeverOpened`, `Local`, `OnNetworkChange`) |
| `EACCES` at a bind | `IoFault.Platform` | `Listen.PermissionDenied(port)` (`NeverOpened`, `Local`, `NotAsIs`) |
| A call the library made wrongly (a recv before the connect finished, `ENOTCONN` on a read, write or shutdown, `EINVAL` on an option, Node `EBADF`...) | `IoFault.Platform` or `Timeout.Platform` (`EAGAIN`, `ETIME`) | `IoFault.CallRejected(operation, code)` (by site, `Defect`, `NotAsIs`) |
| Any other code or exception no row names | `IoFault.Platform(detail)` | `IoFault.Unmapped(site, code, platform)` (by site, `Unknown`, `NotAsIs`) |
| `ETIMEDOUT` on a read or write (the system's TCP gave up) | `Timeout.Platform` | `Closed.LinkLost(LossKind.PeerUnanswered)` (unchanged from the earlier alpha10 row above) |
| JVM `SocketTimeoutException` (only the `java.net` adaptors throw it) | `Timeout.Platform` | `IoFault.Unmapped(site, PlatformCode.Jdk("java.net.SocketTimeoutException"))` |
| A full descriptor table on a Linux JVM in a non-English locale | `IoFault.Platform` (the English phrase was not found) | `Resource.DescriptorsExhausted` / `Connect.DescriptorsExhausted`, read by errno |
| `SocketOperation` | `Connect`, `Accept`, `Read`, `Write` | also `Listen`, `Shutdown`, `Open` |
| `Cause` | `Peer`, `Network`, `Trust`, `Time`, `Caller`, `Local`, `Defect` | also `Unknown` (only an `Unmapped` code has it) |

```kotlin skip="alpha09 API: the code this page replaces"
// alpha09
when (failure) {
    is IoFault.Platform -> log(failure.detail)
    is TransportFailure.Timeout.Platform -> retryLater()
}
```

```kotlin skip="needs the transport module, which the docs samples do not build against"
// alpha10
when (failure) {
    is IoFault.Unmapped -> report(failure.site, failure.code) // the code names the row to add
    is TransportFailure.Connect.OsTimedOut -> retryLater()
    is TransportFailure.Listen.AddressInUse -> pickAnotherPort(failure.port)
    else -> Unit
}
```

## One failure tree, with facts

The socket exceptions and `ConnectionFailureReason` are replaced by one sealed tree, `TransportFailure`, nested coarse to fine
(`Closed`, `Connect`, `UnknownHost`, `Timeout`, `Resource`, `Tls`, `Io`), and one final exception that carries a leaf:
`TransportException(failure)`. TCP's own cases are `TcpFailure` inside `TcpException`. Every leaf answers three facts
(`FailureFacts` in `com.ditchoom.outcome`; **since 5.0.0-alpha16 one `kind` in their place**, see [Error handling](../core-concepts/error-handling.md)):

- `state`: `NeverOpened`, `Ended(delivery)` or `StillUsable(delivery)`, with `delivery` one of `NotSent`, `SentNoAck`, `Acked`;
- `cause`: `Peer`, `Network`, `Trust`, `Time`, `Caller`, `Local` or `Defect`;
- `retry`: `Transient`, `OnNetworkChange`, `PeerSaid.After(wait)`, `PeerSaid.Elsewhere` or `NotAsIs`.

`throwable.failureFacts()` returns `FactsOf.Ours(failure)` or `FactsOf.NotOurs`; a `CancellationException` is never ours. The old
names and their replacements are in `docs/migration/5.0-reorg.tsv`. `QuicCloseException` no longer extends a transport exception:
ask `failureFacts()` for a check that spans modules. A reset that races a connect is `Connect.ResetWhileConnecting`
(`NeverOpened`, `Peer`, `Transient`).

## A TCP connection is a stream

`TcpConnection` is a `BidiStream`: its send half ends with `closeWrite()` (our FIN; under TLS a close_notify first), and reads go on until
the peer ends its own. `SocketController` is gone; `localPort()` and `remotePort()` are on `TcpConnection` itself.

A connection ends in one of two ways. `close()` is graceful: what was written is delivered, then the FIN, and the peer's last bytes are drained
until its end or the goodbye limit. `abort()` is a reset (RST) that drops what is unsent. TCP has no reset of one direction and no way to ask
the peer to stop sending, so there is no `reset(code)` and no `stop(code)`: the compiler refuses both. A write after `closeWrite()` answers
`End.WeFinished`.

On Apple, a TLS connection's `closeWrite()` answers a rejection (`Failure/Rejected/Tcp/HalfCloseNotOnTheWire`) and sends nothing:
Network.framework puts neither close_notify nor a FIN on the wire for a final send under TLS. The direction ends with `close()` or `abort()`.

## Keeping a whole body

`body.readAll(limit) { it.copy() }` copied every byte twice: `readAll` gathered the pieces, then `copy()` copied them again into one buffer. `Gathered` and its `copy()` are gone. A body is now **kept** as the pieces it arrived in, and joined only if a library needs one buffer.

| Want | Write |
|---|---|
| keep every piece, no copy of ours | `body.retainAll(limit)`, which answers `KeptBytes` you close (`use { }`) |
| one buffer, from the injected factory | `kept.contiguous(factory)`, exactly one copy |
| read in place, keep nothing | `body.readAll(limit) { all -> all.forEachRun { } }` |
| the size | `kept.size` |

```kotlin skip="alpha09 API: the code this page replaces"
val whole = response.body.readAll(1.MiB) { it.copy() }.orReturn { return Outcome.failed(it) }
```

```kotlin given="body: ByteIn"
val whole = body.retainAll(1.MiB).orReturn { return Outcome.failed(it) }.use { it.contiguous() }
whole.freeIfNeeded()
```

`retainAll` holds each piece with `Lent.retain()`: a link that can let its buffers go (a socket, a file, an in-memory stream) lends the very buffers the bytes arrived in, so nothing is copied. An HTTP/3 body's bytes are its QUIC stream's own, reused for the next piece, so each piece is copied once as it arrives; `contiguous()` is then one more. An HTTP/2 body is not copied (see "HTTP/2 kept bodies" below). `contiguous()` always copies, even for one piece: a piece's memory belongs to the link it came from. The limit still stops growth: the piece that would pass it fails the read with `End.Overrun` (`Limit.MessageBytes`) before it is held, and what was held is released. A use of `KeptBytes` after `close()` throws `KeptBytesClosed`.

## Message limits have no "unbounded"

`MessageLimit.Unbounded` is gone, and so is `MessageLimit.Bytes`: `MessageLimit` is one value class holding a positive size. Make one with `MessageLimit.of(size)`, which answers `Made.Limit(limit)` or `Made.NotPositive` (never a throw, and zero is not "no limit"). `MessageLimit.Default` (256 KiB) is what an unconfigured channel advertises and enforces; a `when` over `Unbounded` / `Bytes` becomes the one case. A message over the limit ends the reader with `End.Overrun` (`Limit.MessageBytes`), which a WebSocket engine closes with 1009 (RFC 6455 section 7.4.1). Read a message larger than memory a piece at a time with `readEach`; the limit then caps how long one message may run.

## Checked option values answer a `Made`, they never throw

An option value with a rule (a positive duration, a count of one or more, a range) is built by a factory that answers a sealed `Made`: `Made.Ok` holds the value, and each refusal case is named for the rule it breaks and keeps what was given. The constructors are private. `InvalidQuicOption`, `InvalidQuicOptionException`, `PoolLimitOutOfRange`, `PoolSetting`, `BacklogOutOfRange` and `ClaimValueOutOfRange` are deleted.

| Was | Now |
|---|---|
| `IdleTimeout.After(d)` | `IdleTimeout.After.of(d)`: `Made.Ok(timeout)` or `Made.NotPositive(given)` |
| `KeepAlivePolicy.Every(d)` | `KeepAlivePolicy.Every.of(d)`: `Made.Ok(policy)` or `Made.NotPositive(given)` |
| `InitialCongestionWindow.Packets(n)` | `InitialCongestionWindow.Packets.of(n)`: `Made.Ok(window)` or `Made.NotPositive(given)` |
| `QuicCloseLinger.UntilPeerDone(d)` | `QuicCloseLinger.UntilPeerDone.of(d)`: `Made.Ok(linger)` or `Made.NotPositive(given)` |
| `Pacing.Limited(n)` | `Pacing.Limited.of(n)`: `Made.Ok(pacing)` or `Made.NotPositive(given)` |
| `datagramOptions.withRecvQueueLen(n)`, `withSendQueueLen(n)` | the same functions take a `DatagramQueueLength`: `DatagramQueueLength.of(n)` answers `Made.Ok(length)` or `Made.NotPositive(given)` |
| `ConnectPacing.Staggered(d)` | `ConnectPacing.Staggered.of(d)`: `Made.Ok(pacing)`, `Made.TooShort(given)` below 10 ms or `Made.TooLong(given)` above 2 s; `Staggered.RECOMMENDED` is unchanged |
| `SlowStep.Over(d)` | `SlowStep.Over.of(d)`: `Made.Ok(slowStep)` or `Made.NotPositive(given)` |
| `Lifetime.Bounded(d)` | `Lifetime.Bounded.of(d)`: `Made.Ok(bounded)` or `Made.NotPositive(given)` |
| `pool.withMaxConnections(n)`, `withIdleFor(d)` | take a `PoolConnections` (`PoolConnections.of(n)`: `Made.Ok(connections)` or `Made.BelowOne(given)`) and a `PoolIdle` (`PoolIdle.of(d)`: `Made.Ok(idle)` or `Made.Negative(given)`) |
| `Backlog.AtMost(n)` | `Backlog.AtMost.of(n)`: `Made.Ok(backlog)` or `Made.BelowOne(given)` |
| `Dscp.Code(n)` | `Dscp.Code.of(n)`: `Made.Ok(dscp)` or `Made.OutOfRange(given)` |
| `HopLimitPreference.Hops(n)` | `HopLimitPreference.Hops.of(n)`: `Made.Ok(hops)` or `Made.OutOfRange(given)` |
| `FirstBytes.range(a, b)` | `FirstBytes.of(a, b)`: `Made.Ok(bytes)`, `Made.FirstOutOfRange(given)` or `Made.LastOutOfRange(given)`; a constant range is `FirstBytes.matching { it in a..b }` |
| `ShareLimits.Default.withInboxSlots(n)` (and the other two) | `ShareLimits.of(inbox, outbox, slotBytes)`, and the `with` functions, answer `Made.Ok(limits)`, `Made.NoInboxSlots`, `Made.NoOutboxSlots` or `Made.SlotBytesOutOfRange` |

```kotlin given="base: QuicClientOptions, timeout: kotlin.time.Duration"
val options =
    when (val made = IdleTimeout.After.of(timeout)) {
        is IdleTimeout.After.Made.Ok -> base.withIdleTimeout(made.timeout)
        is IdleTimeout.After.Made.NotPositive -> base
    }
```

## HTTP/3 on the shared HTTP shapes

HTTP/3's requests, responses and server handlers use the types HTTP/1.1 and HTTP/2 use (`Method`, `Authority`, `RequestTarget`, `Scheme`,
`Status`, `Fields`, and the sealed `Trailers`), and a server handler can no longer leave a request unanswered. `QpackHeaderField` is
the QPACK codec's own type now (`@InternalHttpApi`): nothing public takes or returns one.

| alpha09 | alpha10 |
|---|---|
| `Http3Request("GET", "example.com", "/")` | `Http3Request(Method.Get, Authority("example.com"), RequestTarget.Root)` |
| `Http3Request(..., body = buffer)`; `request.copy(...)` | `Http3Request(..., body = RequestBody.Bytes(buffer))`; `RequestBody.None` is the default. `Http3Request` is a value: no `copy`, no `componentN` |
| `@OptIn(ExperimentalSansIoApi::class)` to build a request with `Fields` | not needed: `Fields`, `FieldsWriter`, `FieldName` and `FieldIndexOutOfRange` are stable |
| a second `response.send(...)`, `finish()` or `reset(code)` threw `IllegalStateException` | a second `respond(...)` or `reset(code)` writes nothing and returns `Responded.AlreadyAnswered(first)`, holding the answer the first call gave |
| `Http3Request(..., headers = listOf(QpackHeaderField("a", "b")))` | `Http3Request(..., headers = fields)`, `fields` a `FieldList` you built (`fields.add(FieldName("a"), "b")`) |
| `connection.request(method = "POST", authority = a, path = p) { }` | `connection.request(method = Method.Post, authority = Authority(a), path = RequestTarget(p)) { }` |
| `response.status` (an `Int`) | `response.status` (a `Status`); `response.status.code` is the number |
| `response.headers` (`List<QpackHeaderField>`) | `response.headers` (`Fields`, valid until `close()`); `headers.nameIs(i, FieldName("x"))`, `headers.valueText(i)` |
| `response.trailers` (nullable list) | `response.trailers()`: `Trailers.NotReached` until the body ended, then `None` or `Received(fields)` |
| `request.method`, `.path`, `.authority`, `.scheme` (`String`) | `request.head.method` (`Method`), `request.head.target` (`RequestTarget`; `.text` is the text), and `authority`, `scheme` (`Authority`, `Scheme`) on the `Http3ServerExchange` |
| `request.headers`, `request.trailers` | `request.head.fields` (`Fields`), `request.trailers()` as on a response |
| `onRequest: suspend Http3ServerExchange.() -> Unit` | `onRequest: suspend Http3ServerExchange.() -> Responded` (also `Http3RequestHandler`) |
| `response.send(200, headers, body)` | `respond(ResponseHead(Status.Ok, HttpVersion.Http3, fields), body)`; a head only is `respond(ResponseHead(Status.NoContent, HttpVersion.Http3, fields))` |
| `response.sendHeaders(200, headers)` | `respond(ResponseHead(Status.Ok, HttpVersion.Http3, fields)) { write { ... } }` |
| `response.sendTrailers(list)`, then the framework's FIN | `closeWrite(trailers)` in the `respond` block: ends the response with them |
| a handler that answers nothing is answered `500` | does not compile: return what `respond` or `reset(code)` returned |
| `WebTransportRequest(headers = list)`, `WebTransportAnswer(headers = list)`, `offer.headers` | `Fields` |
| `offer.reject(403)`, `WebTransportConnectFailure.Rejected(status: Int, headers)` | `offer.reject(Status.Forbidden)`, `Rejected(status: Status, headers: Fields)` |

`Responded` is sealed: `Sent(bytes)` (the whole answer and its FIN went to QUIC), `Reset(code)`, `NotSent(why)` (the stream or connection
ended before any of it left) and `SentNoAck(why, bytes)` (it ended with part sent). Its constructors are internal, so only a response
call makes one. A QUIC stream or connection that ends under `send` or `finish` is a `NotSent` or `SentNoAck` with the cause in `why`, not an
exception; a handler that throws still resets its stream with `H3_INTERNAL_ERROR`. A request whose method, path or authority is not a
valid `Method`, `RequestTarget` or `Authority` is a malformed message (`H3_MESSAGE_ERROR`): it never reaches the handler.

```kotlin skip="alpha09 API: the code this page replaces"
// alpha09
bindHttp3(Quiche, at = BindTo.Ephemeral, tls = tls, onRequest = {
    if (request.path == "/hello") response.send(200, listOf(QpackHeaderField("content-type", "text/plain")), body)
}) { awaitCancellation() }
```

```kotlin given="tls: QuicTlsConfig, body: ReadBuffer, contentType: Fields"
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.sansio.Fields

// alpha10: every path answers (the bind is written as since alpha21)
bindHttp3(Quiche, BindTo.Ephemeral, tls) {
    serve {
        if (request.head.target.text == "/hello") {
            respond(ResponseHead(Status.Ok, HttpVersion.Http3, contentType), body)
        } else {
            respond(ResponseHead(Status.NotFound, HttpVersion.Http3, Fields.Empty))
        }
    }
}
```

## Server push removed

HTTP/3 server push is gone, client and server, to match HTTP/2: browsers do not support it, so nothing sent a `MAX_PUSH_ID` we could use.
The frames are still parsed so that a peer's push is refused as RFC 9114 says: a client never sends `MAX_PUSH_ID`, and a server's `PUSH_PROMISE`,
push stream or `CANCEL_PUSH` ends the connection with `H3_ID_ERROR` (§7.2.5, §4.6, §7.2.3); a server accepts a client's `MAX_PUSH_ID` and ignores its value (it still refuses one that goes down, §7.2.7), and answers
a `CANCEL_PUSH` or push `PRIORITY_UPDATE` with `H3_ID_ERROR`, since it promised no push.

| alpha09 | alpha10 |
|---|---|
| `exchange.push(path = ..., respond = { ... })` | deleted: send the resource when the client asks for it, or have the page link it |
| `connectHttp3(..., maxPushId = 8)` | the parameter is deleted; no `MAX_PUSH_ID` is sent |
| `connection.pushes`, `Http3ServerPush`, `Http3PromisedRequest` | deleted |
| `Http3Violation.PushIdExceedsMax`, `PushCancelledByClient`, `PushCancelledByServer`, `PushStreamError` | deleted; a push on a client is `Http3Violation.PushDisabled` (`H3_ID_ERROR`) |
| `Http3Fault.CancelPushAboveAllowed` | deleted; a server's `CANCEL_PUSH` to a client is `Http3Fault.CancelPushNotGranted` |
| `Http3Violation.MissingPseudoHeader(name, inPushPromise)` | `MissingPseudoHeader(name)` |
| `Http3ServerExchange` constructor with a push function | `Http3ServerExchange(request, response)` (internal) |
| the `pushThrew` hook of the server connection | deleted |

## HTTP/2 client connections (new)

`:http` has an HTTP/2 client: `connectHttp2` over any sans-io `Transport` that negotiated `h2`, then `send`, `open` and `exchange`. It uses the
types of HTTP/1.1 and HTTP/3 (`Method`, `RequestTarget`, `Status`, `Fields`, `Trailers`), a stream is a plain `SendStream` and `ReceiveStream`
that read and write the link's memory without a copy, and `reset(code)` ends both directions of the stream. Nothing here changes an existing
call except what the table lists.

| Was | Now |
|---|---|
| `H2StreamCode` in `com.ditchoom.http.tunnel` (a `StreamCode`) | `com.ditchoom.http.h2.H2StreamCode`, in `:http2`; a class holding `code: H2Code`, not a `StreamCode` |
| a request with a connection-specific field | `Outcome` failure `FieldNotAllowed(name)`; so is a `:`-named or connection-specific trailer in `closeWrite(trailers)` |
| a body longer or shorter than its `Content-Length` | `LengthMismatch(declared, sent)` |
| (new) no free stream under the peer's `MAX_CONCURRENT_STREAMS` | the call waits up to `Http2Options.slotWait`, then `Busy(HttpBusy.Streams)` |
| a stream refused (`REFUSED_STREAM`) or above the peer's GOAWAY | `NotProcessed(code)`: nothing ran, any method may be sent again |
| (new) `FieldList.release()` | frees a head or trailers the caller took from `Http2Response`; `response.close()` does it for you |

```kotlin given="owner: ConnectionScope, transport: Transport, origin: Origin, request: RequestHead"
import com.ditchoom.http.h2.client.connectHttp2
import com.ditchoom.http.RequestHead
import com.ditchoom.sansio.Transport

// alpha10: the response is read in place; its trailers are known once the body ended
val connection = owner.connectHttp2(transport, origin)
connection.fold({ open ->
    open.send(request).fold({ call ->
        call.response().fold({ response ->
            println(response.head.status.code)
            response.close()
        }, { println("no response: $it") })
    }, { println("not sent: $it") })
}, { println("no connection: $it") })
```

## Behaviour changes

- A UDP send from the Android main thread now answers what the socket answered (`Dropped.Full`, `TooBig`, `Closed`, or, up to alpha18, the typed `DatagramSendException`; from alpha19 `DatagramSend.Failed`) instead of `Sent` for a datagram queued for later. It costs the platform's 24-byte `StrictMode` policy snapshot per send.
- Cancelling the scope of a QUIC connection block (a `serve { }` handler or a `connectQuic { }` block) no longer tells the peer the handler failed. Before, the connection closed at once with application error `handlerFailed` (0x2 by default). Now the plain-form streams still open are reset with the write-cut code, and the connection closes gracefully with NO_ERROR within the options' close linger. A block that throws still closes with `handlerFailed`. Code that caught `CancellationException` in a handler only to close with NO_ERROR can delete that.
- HTTP/3 streams now follow RFC 9218 priority by default: urgency 3, delivered whole before the next stream starts (`Interleaving.WholeFirst`). Before, quiche's own default applied (urgency 127, incremental, so streams of equal priority shared the link). Code that never set a priority keeps compiling, but which of several concurrent responses finishes first can change. To get the old sharing back, open with `StreamPriority.Default.withInterleaving(Interleaving.Incremental)`.
- HTTP clients follow redirects by default. Before, a 3xx answer was the answer (and, in the `:http` client, a `Refused` with the status). Now a 301, 302, 303, 307 or 308 with a usable `Location` is followed up to 10 times, and what you get is the final response, with `reply.chain` naming every hop. Credentials (`Authorization`, `Cookie`, `Cookie2`, `Proxy-Authorization`) are not sent to another origin, a redirect from https to http is not followed, and a redirect that needs request content sent again is not followed when the content cannot be sent twice: you get the 3xx. To get the old behaviour, turn it off for the client or for one request with `Redirects.Off`. Details: [Redirects](../http/redirects.md).

## Stream priority (new)

QUIC streams take an RFC 9218 priority when opened and can change it later. Nothing was removed: this is new API.

| Want | Write |
|---|---|
| open a stream with a priority | `connection.open(StreamPriority.Default.withUrgency(urgency))` |
| a checked urgency (0..7) | `when (val u = Urgency.of(level)) { is Urgency.Made.Ok -> u.urgency; Urgency.Made.OutOfRange -> … }` |
| share the link with streams of the same urgency | `.withInterleaving(Interleaving.Incremental)` |
| change it later | `stream.reprioritize(priority)` (HTTP/3 also sends PRIORITY_UPDATE) |

## HTTP/2 tunnel streams reset the whole stream

RST_STREAM ends both directions of an HTTP/2 stream (RFC 9113 sections 5.1 and 6.4), but `ResettableSendStream.reset` promises to leave the other direction alone. So an HTTP/2 tunnel stream is no longer a `ResettableSendStream`; `reset` is on the stream itself. QUIC, WebTransport and data channels keep `ResettableSendStream`.

| Was | Now |
|---|---|
| `(stream as ResettableSendStream<H2StreamCode>).reset(code)` | `(stream as H2PipeStream).reset(code)` |
| after a reset, our reads went on until the peer answered | our reads end `End.WeReset(code)` and our writes fail `End.WeReset(code)` at once; the peer reads `End.PeerReset(code)` |

## HTTP/2 tunnels on the connection

An HTTP/2 tunnel is now a stream of an `Http2Connection` (`:http`): the same connection carries requests and tunnels, and `:http-tunnel` depends on `:http`
(it moved from the Protocols layer group to ClientsAndAdapters). `Http2Tunnels(transport, scope, settings, policy)` still dials one connection at the first
`open`; the connection is now an `Http2Connection` pumped where `scope` runs.

| Was | Now |
|---|---|
| a tunnel had an HTTP/2 connection of its own; requests could not share it | `Http2Tunnels(connection, scope)` opens tunnels on a connection that also carries requests; `connection.tunnel(ExtendedConnect(...))` answers an `Http2Tunnel` |
| a tunnel asked for when every stream was in use answered `TunnelRefusal.Busy` at once | it waits for a free stream, at most `Http2Options.slotWait` (30 seconds by default), then answers `TunnelRefusal.Busy` |
| the server's refusal of an extended CONNECT (a non-2xx status), our send half open | the stream is reset with CANCEL when the refusal is released, so the server does not hold our open half |
| `:http-tunnel` in the Protocols layer group, depending on `:http-core`, `:http1`, `:http2` | ClientsAndAdapters, and it also depends on `:http` (an `api` dependency) |
| (new) `com.ditchoom.http.ExtendedConnectNotEnabled`, a new leaf of the sealed `HttpRejected` | the failure `Http2Connection.tunnel` answers when the server's SETTINGS did not enable extended CONNECT; nothing was sent. A `when` over every `HttpRejected` with no `else` needs a branch for it |
| (new) `Http2Tunnel`, `Goodbye`, `Http2Connection.tunnel`, `Http2Connection.memory` | the tunnel handle (`goodbye(bound)` waits for the peer's end, then resets with CANCEL), how its goodbye ended, and the factory heads are copied into |

## HTTP/2 kept bodies

`body.retainAll(limit)` and `Lent.retain()` on an HTTP/2 response (and on an HTTP/2 tunnel stream) used to copy every piece, so the peer's window reopened as each piece was read. They now keep the piece's own memory, with no copy, and pay the piece's flow-control credit at the moment it is kept (WINDOW_UPDATE goes out then), so a body larger than the stream window (1 MiB by default) can be kept whole without stalling itself. The memory stays pinned until you close the `KeptBytes`; nothing about calling `retainAll` changes.

| Was | Now |
|---|---|
| `retainAll(4.MiB)` of a 3 MiB HTTP/2 body copied 3 MiB (one buffer per piece, from the connection's injected factory) | copies 0 bytes; each piece is the receive chunk it arrived in |
| the peer's window reopened as pieces were read, whether or not they were kept | the peer's window reopens as pieces are kept; the memory is released when `KeptBytes.close()` runs |
| (new) a kept piece pins its whole receive chunk | a 100-byte piece pins its chunk until closed; `kept.contiguous()` (one copy) and closing the pieces frees them sooner when the body is small |
| (new) kept pieces count against the connection's `Limits.maxHeldBytes` (64 MiB by default) | keep no more than `retainAll`'s `limit`, and give that limit below the held-bytes limit |

`contiguous()` still copies exactly once. HTTP/3 bodies are unchanged: one copy per piece.

## Server lane interfaces moved to http-core

`RequestEvents` and `MessageContent` are not HTTP/1.1 things (a request's content and end going to a handler; a response's content pulled by the connection), so they now live in `com.ditchoom.http` beside `ResponseEvents` and `MessageContent`, and an HTTP/2 server shares them with the HTTP/1.1 one. Nothing about them changed but the package. `Requests`, `H1Exchange` and `Answered` stay in `http1`, because they name an HTTP/1.1 exchange.

| Was | Now |
|---|---|
| `com.ditchoom.http.h1.RequestEvents` | `com.ditchoom.http.RequestEvents` |
| `com.ditchoom.http.h1.MessageContent` (and `MessageContent.None`) | `com.ditchoom.http.MessageContent` |

Change the two imports; no other code changes.

## One content type, one watch, one unfinished report for every HTTP version

| Was | Now |
|---|---|
| `com.ditchoom.http.MessageContent` and `com.ditchoom.http.MessageContent` (and each `.None`) | `com.ditchoom.http.MessageContent` (and `MessageContent.None`): one interface, the pulled content of a request or of a response |
| `com.ditchoom.http.h3.Http3Unfinished`, `Http3RequestUnfinished` (`NotSent`, `SentNoAck`), `Http3RequestDelivery` | `com.ditchoom.http.HttpUnfinished` with its `requests` as `RequestUnfinished.NotSent(id)` and `RequestUnfinished.SentNoAck(id, bodySent)`, the types HTTP/1.1 and HTTP/2 already report. An HTTP/3 request's `bodySent` is `BodySent.Uncounted`, because that connection does not count the bytes of a body it hands to QUIC |
| `RequestUnfinished.SentNoAck(id, bodySent: ByteCount)` | `RequestUnfinished.SentNoAck(id, bodySent: BodySent)`: `BodySent.Counted(bytes)` where the connection counts the body (HTTP/2), `BodySent.Uncounted` where it does not (HTTP/3) |
| `ContentLengthMismatch(declared: Long, offered: Long)` | `ContentLengthMismatch.Passed(declared, offered)` (more content than declared) and `ContentLengthMismatch.Short(declared, offered)` (less); a mismatch caught at the send of a head, before any content, is `ContentLengthMismatch.Declared(declared)` |

`H3Watch` was internal; it is now the shared `HttpWatch`, and the HTTP/3 link names (`h3#N`) do not change.

## The server types of every HTTP version are in `http-core`; the HTTP/3 server answers on them

`ServerExchange`, `ServerRequest`, `ServerResponseBody`, `HttpServer` and `ServedConnection` (package `com.ditchoom.http.server`) were in the artifact `http`; they are now in `http-core`, in the same package, so no import changes.
An HTTP/3 server answers on the same exchange the HTTP/2 server does, and the same rows (`HttpServerContract`) run against both.
`http-core` now depends on `io` (the stream types the exchange names), so `http-core`, `http1` and `http2` bring kotlinx-coroutines to their classpath; their sources still name none of it.

| Was | Now |
|---|---|
| artifact `http`: `com.ditchoom.http.server.ServerExchange`, `ServerRequest`, `ServerResponseBody`, `HttpServer`, `ServedConnection` | artifact `http-core`, same package and names |
| `onRequest = { response.send(Status.Ok, fields, body) }` | `onRequest = { respond(ResponseHead(Status.Ok, HttpVersion.Http3, fields), body) }` |
| `response.send(Status.NotFound)` | `respond(ResponseHead(Status.NotFound, HttpVersion.Http3, Fields.Empty))` |
| `response.sendHeaders(status, fields)`, `response.writeBody(chunk)`, `response.finish(trailers)` | `respond(head) { write { ... }; closeWrite(trailers) }`; the block's return ends the response |
| `response.reset(Http3ErrorCode.REQUEST_REJECTED)` (a `Long`) | `reset(QuicAppErrorCode(Http3ErrorCode.REQUEST_REJECTED))` on the `Http3ServerExchange` |
| `request.method`, `request.path`, `request.headers` | `request.head.method`, `request.head.target`, `request.head.fields` |
| `request.scheme`, `request.authority` | `scheme` on the `Http3ServerExchange`; `authority` there too, and since alpha14 `request.authority`, a `RequestAuthority` |
| `request.body` (a `ByteIn`) | `request.body` (a `ReceiveStream`, which is a `ByteIn`) |
| `com.ditchoom.http.h3.server.Responded` | `com.ditchoom.http.Responded` |
| `bindHttp3(..., qpackCapacity = c, replaySafety = r, webTransport = w)` | `bindHttp3(..., options = Http3ServerOptions.Default.withQpackCapacity(c).withReplaySafety(r).withWebTransport(w))`; the same for `serveHttp3` |
| `Http3ReplaySafety.isReplaySafe(request: Http3ServerRequest)` | `isReplaySafe(request: RequestHead)` |
| `Http3Server.stopAccepting()` | the same, now the override of `HttpServer.stopAccepting()` |
| `Http3ServerRequest`, `Http3ServerResponse` (public) | internal: use the exchange |

`scripts/convert-h3-server-handlers.py` converts handlers of the old shape in a source tree; run it, then fix what the compiler still names.
