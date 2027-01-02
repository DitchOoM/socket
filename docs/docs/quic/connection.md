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

`connectQuic(host, port, alpn)` opens a connection and answers an `Outcome`: the connection once the
handshake completed, or why there is none, in the cases a TCP connect answers, all of them a `NotOpened`: `OptionRefused` (holds a `QuicRejected`: an option this
platform cannot honour, before anything opened), `Untrusted` (the server's certificate), `NoCommonProtocol` (the
server took none of the offered protocols), `EarlyDataRefused`, or the other groups of `NotOpened` (no such name, no route, refused, no
answer in time, a handshake that failed). The application protocol is the required `Alpn` argument.
The block form runs your block with the connection as its receiver and closes it when the block returns, throws or
is cancelled:

```kotlin
val connected = connectQuic(Quiche, Dial("example.com", 443), Alpn("myproto")) {  // this: QuicConnection
    openStream {                                                                       // this: QuicStream
        // Write: the bytes are built in the stream's own memory, so there is nothing to free.
        write { writeText("hello quic!") }
            .fold({ closeWrite() }, { Outcome.failed(it) })    // our FIN: the request is complete
            .fold(
                // Read the response: the block is lent the bytes, and those it leaves unread are the next read's.
                { read { readString() } },
                { Outcome.failed(it) },
            )
    }
}
connected.fold(
    { opened -> println(opened) },                                // the block's value: StreamOpen<Outcome<String, Failure>>
    { why ->
        when (why) {
            is OptionRefused -> println("not opened: ${why.why}")   // a QuicRejected: an option this platform cannot honour
            is Untrusted -> println("certificate refused: ${why.why}")
            is NotOpened -> println("no connection: $why")
            else -> println(why)
        }
    },
)
```

`TransportConfig.connectTimeout` of the `config` argument bounds the whole connect.

### Link-local addresses

A link-local IPv6 address (`fe80::…`) needs the interface it is on, its zone. No host text holds one (`Host.parse` answers `ZoneInText`), so give it typed,
by the interface's name or number:

```kotlin
val peer = Host.Literal(IpAddress("fe80::1%en0"))                                  // user input: IpAddress.parse
val greeted = connectQuic(Quiche, Dial(peer, Port(4433)), Alpn("myproto")) {
    openStream { write { writeText("hello neighbour!") } }
}
```

It is the same for `Origin.Https(peer, port)`, which `connectHttp3` and WebTransport take, and for `BindTo.at(IpAddress("fe80::1%en0"), port)` on a server.
The zone stays on this host: it is no part of the server name, the certificate check or the `:authority`. A zone no interface has fails at once: a connect
with `NotOpened`, a bind as an address the host does not have.

## Owners

A connection, and a listener, can belong to an owner (`connectionScope { }`), which ends everything it holds when it ends.
`connectQuic` and `bindQuic` come in three forms: plain on an owner (the connection or listener is yours to use, and ends
with the owner), a block on an owner (the block's end closes it), and a block that makes its own owner:

```kotlin
connectionScope {
    connectQuic(Quiche, Dial("example.com", 443), Alpn("myproto")).fold(
        { connection ->
            // The connection ends with this scope, or earlier through close() or abort(code).
            val report: ShutdownReport = connection.close(QuicAppErrorCode(0), within = 5.seconds)
            println(report)
        },
        { why -> println("not connected: $why") },
    )
}
```

`close(code, within)` delivers what was written, for ten seconds at most by default, and then tells the peer your code: a protocol on QUIC says
its own "no error" there (HTTP/3's is 0x100). `abort(code)` cuts: what is on its way is lost, and it needs a code, because throwing work away has a reason.
Both send an application's CONNECTION_CLOSE; QUIC's own error codes are the library's to send.

The code is your own type, an enum that implements `CloseCode`; the peer reads it with `end.closedWith<ChatClose>()` and gets a known code of that type, or the number it has no name for:

```kotlin skip="the chat app's close codes are declared by the samples' own fixtures"
enum class ChatClose(override val code: Long) : CloseCode { UserLeft(1), TooManyMessages(2) }
connection.close(ChatClose.TooManyMessages)
```

Text goes only where the standard has a field for it, the reason phrase of CONNECTION_CLOSE: `close(code, text)` with a `QuicCloseText`, made from a String or from UTF-8 bytes in a buffer, at most 512 bytes. A longer text is refused before anything closes
(`TextRefused.TooLong(bytes, most)`); `QuicCloseText.cut(message)` cuts on purpose, never inside a character. The peer's text is for a log; nothing decides on it.

`close` answers a `ShutdownReport`: `Clean.Confirmed` (every stream byte was seen acknowledged), or `Incomplete` with a `QuicUnfinished` that lists, per stream, the bytes
`notSent`, `sentNoAck` and `acked` (the delivery words of `QuicStreamDelivery`) and the datagrams that never left. A
failure ends the smallest unit: a stream block that throws resets only its stream (`StreamOnThrow` says otherwise, e.g.
`StreamOnThrow.CutConnection`), and a cancelled stream block resets its stream once everything it wrote is acknowledged.
A listener's `stopAccepting()` refuses new clients and leaves the port and its connections until the owner ends.

## Server

`bindQuic(at, alpn, tls)` binds a UDP socket and answers an `Outcome`: the `QuicListener`, or why nothing
is served, `QuicRejected` or `NotBound(at, why)`. `BindTo.Ephemeral` takes a free port of the system's choice (read it
back from `port`). The block form runs with the listener as its receiver and closes it when the block returns.

```kotlin given="identity: TlsIdentity"
val tls = QuicTlsConfig.of(identity)
bindQuic(Quiche, BindTo.anyAddress(Port(4433)), Alpn("myproto"), tls) {
    // One handler per connection (this: QuicConnection), placed by the library; returns once the listener is closed.
    // A handler that throws ends only its own connection.
    serve {
        // One handler per peer-opened stream; returns how the connection ended.
        acceptEachStream {
            if (this is QuicStream) {
                readEach { write(this) }   // echo each read back, in place
            }
        }
    }
}.orReturn { return Outcome.failed(it) }   // NotBound or QuicRejected
```

**The certificate comes from memory.** `QuicTlsConfig.of` takes the `TlsIdentity` a TCP server takes: PEM text
(`TlsIdentity.pem(chain, key)`) or a PKCS#12 store (`TlsIdentity.pkcs12(store, password)`), each a buffer the bind reads once and does
not keep, so you may clear it when the bind answered. The private key is never written to a file. An identity that cannot be used refuses the bind with `QuicRefusal.Identity(fault)`, whose `fault` is the
word TCP uses (`KeyDoesNotMatch`, `WrongPassword`, `Incomplete`, ...).

Certificates that are files are read with `:file`, whose failures are typed:

```kotlin given="chainPath: FilePath, keyPath: FilePath"
import com.ditchoom.file.path.FilePath
import com.ditchoom.file.FileSystem
import com.ditchoom.file.System
import com.ditchoom.file.readWhole

val chain = FileSystem.System.readWhole(chainPath, atMost = 1.MiB).orReturn { return Outcome.failed(it) }
val key = FileSystem.System.readWhole(keyPath, atMost = 1.MiB).orReturn { return Outcome.failed(it) }
val tls = QuicTlsConfig.of(TlsIdentity.pem(chain, key))   // free both buffers once the bind answered
```

**Handlers are concurrent and not on one thread.** Each connection's handler runs on its own, so two handlers may be running on
different threads (and, where the platform has loops, on different loops) at the same moment, and one handler may resume on a
different thread after each suspension. Do not keep thread-confined state or a thread-local in a handler, and guard whatever
handlers share as you would between any two coroutines. A handler that throws ends only its own connection.

`listener.accept(wait)` is the other way to take connections, one at a time: use `accept` or
`serve`, not both. It has no default: `Deadline.UntilClosed` waits until the listener stops. It answers `QuicAccept.Accepted(connection)`, `QuicAccept.DeadlinePassed`
(a connection that comes later is the next accept's), or `QuicAccept.StoppedAccepting`.

### 0-RTT is in the type of the server

A client that resumes a session can send data before the handshake completes. Such 0-RTT data saves a round trip, and it can be a **replay**: somebody who recorded a
client's first datagrams can send them again. So a server refuses it, unless its bind says `EarlyData.Accepted`:

```kotlin given="identity: TlsIdentity, out: WriteBuffer"
bindQuic(Quiche, BindTo.anyAddress(Port(4433)), Alpn("myproto"), QuicTlsConfig.of(identity), EarlyData.Accepted) {
    serve { // this: EarlyQuicConnection
        acceptEachEarly { arrival ->
            when (arrival) {
                is Arrival.Confirmed -> arrival.stream.readEach { readInto(out) }
                // Its bytes may be a replay: wait for the handshake, or say with acceptReplay(...) that a second run is harmless.
                is Arrival.Early -> arrival.confirmed().fold({ it.readEach { readInto(out) } }, { println("the handshake never ended: $it") })
            }
        }
    }
}
```

Only an `EarlyQuicConnection` has `acceptEachEarly` and `acceptUniEachEarly`. Everything else, `acceptEach` and `acceptEachStream` on such a connection too, hands over a
stream once the handshake completed, so code that never asked for 0-RTT cannot be handed data that may be a replay.

A server keeps up to 1,024 connections that wait to be accepted; `QuicServerOptions.withAcceptQueue(AcceptQueueLength)` sets another
number. While that many wait, a new client is refused with CONNECTION_REFUSED at its first packet and the server keeps nothing of
it. A connection that ends while it waits stays in the queue when it received streams or datagrams nobody read: `accept` answers it, what it
received can be read, and then its end is told. One with nothing to read leaves the queue. New clients are refused the same way while
16 MiB arrived for the connections that wait, open and ended ones together. No open connection is cut for that: each may send until its window
is full, so a server that accepts slowly sets a smaller `initialMaxData` or a shorter queue. A connection that ends while the ended ones alone
hold 16 MiB is let go with what it received, and the observer is told (`EndedConnectionLetGo`).

**Stateless resets (RFC 9000 §10.3).** The server gives every connection id it issues a reset token, derived from the id
under a secret key the server draws for itself and never exposes. When a packet arrives for an id the server no longer
holds, it answers with a stateless reset: a short random packet ending in that id's token, always smaller than the
packet it answers, so it amplifies nothing and two endpoints cannot loop. A client that receives one ends at once with
`QuicConnectionEnd.Network.Unexplained`, rather than waiting out its idle timeout. The key lives only as long as the
server, so a restarted server can't reset the clients of the one it replaced.

## Streams

A stream has independent send and receive sides, `QuicStream.send` and `QuicStream.receive`, and is itself both a `ByteIn` and a
`ByteOut`: inside `openStream { }` its verbs are called with no receiver name. The methods map directly onto QUIC frames:

| Call | Effect |
|------|--------|
| `write { … }` | Build a message in the stream's own memory and send it whole. The library frees it. The default choice. |
| `send.write(buffer)` | Send every remaining byte, in pieces as room appears, suspending while the send queue is full, and move `buffer` past them; you keep it. |
| `send.trySend(buffer)` | Queue all of `buffer` or none and return at once, never suspending; `buffer` is never moved. |
| `send.write(value, encoder)` / `send.trySend(value, encoder)` | Encode a value on your thread and queue all of it or none: waiting for room, or at once. A codec is an encoder too, and [`queue(value, codec)`](../core-concepts/sending) is the same `write` here. |
| `send.write(buffer, SendEnd.Finish)` / `send.closeWrite()` | Send, then half-close the **send** side only (FIN). The receive side stays open: the request/response pattern. |
| `send.reset(code)` | Abandon the send side (`RESET_STREAM`) with an application error code. |
| `read { … }` | Inside `openStream { }` the stream is the receiver, so every verb is called as on a socket. Lend your block the next bytes (they are its receiver, `readInt()` and the rest); those it leaves unread are the next read's. `atLeast` waits for more in one piece. Answers an `Outcome`: your block's value, or the `Failure` why it did not run. |
| `readEach { … }` | `read` again and again until the stream ends, and answer how it did. |
| `read(decoder, maxFrameBytes) { value -> … }` / `readEach(decoder) { … }` | Wait for the next whole message, decode it in place, and run your block on the value; `readEach` until the stream ends. |
| `stop(code)` | Stop reading and tell the peer to stop sending (`STOP_SENDING`). |

These are TCP's verbs, answering TCP's `Outcome` and `Failure`. A stream's own ends are:

| What happened | `Failure` |
|---|---|
| The peer finished its side | `End.PeerFinished` |
| The peer reset its side, or told us to stop sending | `End.PeerReset(code)`, a `QuicAppErrorCode` |
| The peer closed the connection | `End.PeerClosed(code, reason)`: a `QuicAppErrorCode`, or a `QuicErrorCode` for a transport error |
| We finished, reset or closed | `End.WeFinished`, `End.WeReset(code)`, `End.WeClosed(code)` |
| The connection was lost | `End.Lost(kind)`: `LossKind.IdleTimeout` (nothing came for the idle time, whatever the platform said of the network), or one of `QuicLoss` (`NoUsablePath`, `LocalAddressGone` for a way back that was refused at once, ...) |
| A deadline passed | `DeadlinePassed(bytesTaken)`; a send's also resets the stream, so the peer takes no part for the whole |

Every later call answers the same end. `connection.awaitEnd()` has the connection's end in full.

A value is atomic: it is queued whole or not at all. One whose encoding needs more than a stream takes for one value
(1 MiB) answers `TooLarge`, queues nothing and leaves the send side open. Your encoder runs once, on
your thread, and must not suspend or block; what it throws is rethrown unchanged, with nothing queued.

A message is held in one piece up to `maxFrameBytes`. One the decoder throws on answers `NotDecoded` and is skipped. One
over the limit (`End.Overrun`), or whose size cannot be told, ends the reads and stops the stream; a stream finished
inside a message answers `End.Truncated`.

A send side has one sender at a time: `write` and `finish` from many coroutines take turns, in the order they came, and each is
sent whole. `trySend` and `tryFinish` never wait: they answer `Busy(BusyKind.Sender)` while another call sends and
`Busy(BusyKind.FlowWindow)` without room, which `awaitRoom` waits for.
`reset` is never refused.

Each stream carries an `id: QuicStreamId` whose bits tell you `isClientInitiated` /
`isServerInitiated` and `isBidirectional` / `isUnidirectional` (RFC 9000 §2.1).

### Unidirectional streams

`connection.openUni()` opens a stream this side only sends on. By convention you write a
stream-type prefix as the first bytes, then `closeWrite()` sends the FIN. A peer-opened unidirectional
stream reaches `acceptEachStream` as a `QuicReceiveStream`.

## Datagrams (RFC 9221)

Unreliable datagrams are off by default: enable them by setting `datagrams` to `DatagramSupport.Enabled`. Each whole
buffer is one datagram; there is no retransmission, and a datagram larger than the path allows is
refused.

```kotlin given="ping: ReadBuffer"
import com.ditchoom.io.datagram.DatagramNegotiation
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.receiveEach

val opts = QuicClientOptions.Default.withDatagrams(DatagramSupport.Enabled())

connectQuic(Quiche, Dial("example.com", 443), Alpn("myproto"), opts) {
    // The handshake settled whether the peer carries datagrams: only a negotiated answer holds an endpoint.
    when (val negotiation = datagrams) {
        is DatagramNegotiation.Negotiated -> {
            val datagrams = negotiation.datagrams
            // Send: never suspends and never throws; the answer says what became of the datagram.
            val sent: DatagramSend = datagrams.send(ping)

            // Receive: your block sees each datagram in place, valid only during the call.
            datagrams.receiveEach { println(it.payload.readString()) }
        }
        DatagramNegotiation.NotNegotiated -> println("the peer does not carry datagrams")
    }
}
```

`connection.datagrams` answers whether datagrams were negotiated, and is known as soon as you hold the connection: it is
`DatagramNegotiation.Negotiated` when both ends enabled datagrams (this end set `DatagramSupport.Enabled`, and the peer's transport
parameters carry a `max_datagram_frame_size` above zero, RFC 9221 section 3) and `DatagramNegotiation.NotNegotiated` otherwise. A
`NotNegotiated` connection has no datagram endpoint, so there is no send that answers `TooBig` forever and no receive that waits for
nothing. 0-RTT does not change this: the early-data block of a resumed connect opens streams only, and the connection a connect or an
accept hands you is handed once the handshake has settled datagrams.

`Negotiated.datagrams` is the same `Datagrams.OnePeer` every datagram transport gives (a connected UDP socket, WebTransport, the
lossy data channel's shape): `send(payload)` never suspends and answers `DatagramSend.Sent` when the datagram entered the send
queue (it can still be dropped by `DatagramOverflow.EvictOldest` or `DatagramMaxAge` before it leaves), or `DatagramSend.Dropped`
with the reason: `Full` (the send queue has no room: send again later or drop it), `TooBig` (past `datagrams.maxPayload`: a
smaller datagram can succeed) or `Closed` (the connection ended, or `datagrams.close()` ended the datagram
flow). A drop is a fact to read, never an exception. A datagram never has an acknowledgement the sender sees, so there is no
`Acked`: a stream (`QuicStreamDelivery`) can also be `Acked` or `SentNoAck`, a datagram cannot.

To send a buffer you own, free it yourself, and allocate it from the connection's `bufferFactory`; a send borrows the buffer, so the
caller's position is where it was and the same buffer can go again:

```kotlin given="connection: QuicConnection"
import com.ditchoom.io.datagram.DatagramNegotiation

val datagram = connection.bufferFactory.allocate(4.bytes)
try {
    datagram.writeInt(1)
    datagram.resetForRead()
    when (val negotiation = connection.datagrams) {
        is DatagramNegotiation.Negotiated -> negotiation.datagrams.send(datagram)
        DatagramNegotiation.NotNegotiated -> Unit
    }
} finally {
    datagram.freeNativeMemory()
}
```

`negotiated.receive { it.payload.readString() }` (on the `Negotiated.datagrams` endpoint) receives one datagram and answers `DatagramReceipt.Received(value)`, or
`DatagramReceipt.Closed(end)` once the datagram flow or the connection ended. `end` is the `End` the connection's streams have too: `End.ByPeer` with the peer's code,
`End.ByUs`, or `End.Lost`; `end.kind` says in one word what to do about it.
The datagram is lent to the block: it is valid only inside it, and a use after throws `LentAfterScope`. `it.copy()` keeps the bytes.
A second receive at the same time is a `ConcurrentReceiveException`.

## Buffers: `BufferPool.io`

Closing a stream is about *promptness*: a connection's open streams are reset or completed when its
block ends (see [the overview](./intro#who-closes-what)). The thing you must not drop is a **buffer**:
it isn't owned by the connection. Free it in a `finally`.

Allocate from the connection's `bufferFactory`, not a global. Every QUIC backend hands buffer
addresses straight to native code (quiche over FFM/JNI on JVM/Android, quiche cinterop on Linux and
Apple), so the buffers handed to the datagram queue must be **native memory**. `bufferFactory`
defaults to `BufferPool.io`, the factory that guarantees this on every platform:

```kotlin
import com.ditchoom.buffer.pool.BufferPool

// The QUIC default: what `QuicConnection.bufferFactory` returns unless you override it.
val factory = BufferPool.io
```

To override, pass `TransportConfig.Default.withBufferFactory(…)` as the `config` of `connectQuic`. Whatever the connection ends
up with is what `connection.bufferFactory` reports, so `connection.bufferFactory.allocate(n)`
always matches the connection.

A buffer without native memory fails before anything is enqueued, with an
`IllegalArgumentException` (a call-site bug, not a peer event) whose message names the buffer, where it was headed, and where to allocate from. The
connection is unaffected; a correctly allocated write can follow. A heap buffer only *looks* like a
platform detail: the JVM's `BufferFactory.Default` allocates direct memory, Linux Kotlin/Native's
allocates a managed `ByteArray`, and `BufferFactory.managed()` is heap everywhere, JVM included.

## Server Certificate Trust

How a client checks its server is one value, `CertificateCheck`, set with `QuicClientOptions.withCertificateCheck`. TCP takes the same one, and so does HTTP for every version: `HttpSettings.withTls(TlsConfig.Default.withCertificateCheck(check))`. The options that `withHttp3` takes (`Http3QuicOptions`) have no such setting, so a check cannot be said twice:

| Value | What decides |
|---|---|
| `CertificateCheck.Required.Default` | the platform's own roots, and the certificate has to name the server; this is the default |
| `.withRoots(roots)` | with `TrustedRoots.only(pem)` your authorities, on every platform; nothing the system trusts counts beside them |
| | with `TrustedRoots.systemAnd(pem)` your authorities beside the platform's: a chain to either passes |
| `.withHostnameCheck(HostnameCheck.Skipped)` | the chain, for whatever name; the name you dial is still sent. Needs `@OptIn(InsecureTlsApi::class)` |
| `.withPins(pins)` | the chain, **and** one of the keys on the path that was checked is pinned |
| `.withVerifiers(verifiers)` | the chain as above, **and** your own rule accepts it |
| `CertificateCheck.PinnedKey.of(pins)` | the key of the server's own certificate alone: no root, no name and no date, for a device with a certificate of its own |
| `CertificateCheck.ShortLivedCertificate.of(hash)` | the certificate's hash alone, as a browser's `serverCertificateHashes`: no root and no name is asked, and W3C's rules hold (valid now, for 14 days at most, a P-256 key) |
| `CertificateCheck.VerifiersOnly.of(verifier)` | your rule alone; needs `@OptIn(InsecureTlsApi::class)` |
| `CertificateCheck.Skipped` | nothing: anybody may answer for the server. For tests on one machine; needs `@OptIn(InsecureTlsApi::class)` |

The name is one of the certificate's subject alternative names; a common name is not looked at.

The marker is `com.ditchoom.transport.tls.InsecureTlsApi`, beside `CertificateCheck` and the other TLS types: `import com.ditchoom.transport.tls.InsecureTlsApi`.

A PEM text is read when the roots are made, not at the connect: `TrustedRoots.only` answers with `NotRoots` for a text without a certificate, one that
cannot be read, and one that is no authority.

The platform's roots are the JVM trust store (`cacerts`) and the system CA bundle on Linux (which also loads what `SSL_CERT_FILE` and `SSL_CERT_DIR`
name; the JVM and macOS do not read them).
On **Android** the platform's own trust manager decides, with the server's name, so the app's network security configuration
(`<trust-anchors>` and `<pin-set>`, also per domain) applies as it does over TCP; a refusal is `PeerCertificateRejection.ChainNotVerified`.
Your own roots, or `ShortLivedCertificate`, replace the platform's trust, its pins included.
With Kotlin/Native on **macOS, iOS, tvOS and watchOS** the system's own trust decides,
through Security.framework (an SSL policy for the server name), so
roots installed by MDM or the user, on macOS the keychain with its trust settings, OS revocation and certificate-transparency policy all apply;
a refusal is `PeerCertificateRejection.UntrustedBySystem`. The [TLS page](../core-concepts/tls-support-matrix.md#quic-on-apple) says what this means for
time, network use and programs without a login session.
A host whose default store has no certificate in it refuses the connect with `QuicRefusal.Platform.NoSystemRoots`, which says where it looked.

A certificate is named by its SHA-256:

```kotlin given="current: CertificateHash, next: CertificateHash"
import com.ditchoom.transport.tls.CertificateCheck

val byHash = QuicClientOptions.Default.withCertificateCheck(CertificateCheck.ShortLivedCertificate.of(current, next))
```

A key is pinned by its text: `sha256/` and the 44 characters of base64 of the 32-byte SHA-256 of the server's **public key**. What is hashed is the
certificate's SubjectPublicKeyInfo, the DER of the key together with its algorithm, so a renewed certificate of the same key has the same pin. For a
certificate made with `openssl req -x509 -newkey ec ...` the pin is printed by

```sh
openssl x509 -in server.pem -pubkey -noout | openssl pkey -pubin -outform DER | openssl dgst -sha256 -binary | openssl base64
# iDwPRF5HbQ5ElRwKrfOigw3bF1WERznTQP9lYMkxreg=    put sha256/ before it:  sha256/iDwPRF5HbQ5ElRwKrfOigw3bF1WERznTQP9lYMkxreg=
```

A refusal (`TrustFailure.Key`) prints the pins of the keys the server really had, in the same text. A pin is made from text, from the hash, or from
the certificate, and each says what was wrong when it is no pin:

```kotlin given="fromAQrCode: String, hash: ReadBuffer, certificate: ReadBuffer"
import com.ditchoom.transport.tls.KeyPin
import com.ditchoom.transport.tls.NotAKeyPin

// the text: "sha256/" and 44 characters of base64. A bare base64 is NotAKeyPin.Text(looksLike = BareBase64), which says to put "sha256/" before it
val text = KeyPin.parse(fromAQrCode).orReturn { return Outcome.failed(it) }
// the 32 bytes of the SHA-256 of the key; any other size is NotAKeyPin.Digest(size)
val fromHash = KeyPin.sha256(hash).orReturn { return Outcome.failed(it) }
// the certificate, DER or PEM (of a chain, the first): its key is hashed here. Nothing else is NotAKeyPin.Certificate
val fromCertificate = KeyPin.ofCertificate(certificate).orReturn { return Outcome.failed(it) }
println("pin: $text $fromHash $fromCertificate")
```

Pinning, beside a chain or alone:

```kotlin given="now: KeyPin, next: KeyPin"
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.KeyPins

val besideTheChain = CertificateCheck.Required.Default.withPins(KeyPins.of(now, next))
val aDevice = CertificateCheck.PinnedKey.of(KeyPins.of(now, next))
```

Beside a chain a pin may be of any key on the path that was checked, so also of your authority. A certificate that the server sent and that is not on
that path does not count.

For a rule of your own, such as a list of servers that are let in, use a `ServerCertVerifier`. It receives the server's **whole** chain (DER, leaf
first) once the handshake completes and before your block runs, and answers with a typed verdict:

```kotlin given="letIn: suspend (com.ditchoom.buffer.ReadBuffer) -> Boolean"
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
val options =
    QuicClientOptions.Default.withCertificateCheck(
        CertificateCheck.Required.Default.withVerifiers(
            listOf(
                ServerCertVerifier { chain ->
                    if (letIn(chain.leaf)) ServerCertVerdict.Trusted else ServerCertVerdict.Rejected("not on the list")
                },
            ),
        ),
    )
```

Verifiers are **additive**. With `CertificateCheck.Required` (the default), they are consulted only for a chain the platform
already accepted, so they can narrow trust but never widen it. A verifier that throws has rejected it too. The first rejection ends the
connect as `Untrusted`, whose `why` (`TrustFailure.Chain`, `TrustFailure.Key` or `TrustFailure.Hash`) says why, and the server is told with the TLS alert the refusal calls for; the connection is never
handed to your block, so no application data is sent.

A resumed connection's trust was settled by the connection that issued its ticket, so a ticket carries the server name and the certificate check it was won under.
A connection to another name or with another check does not offer it, whether the library's store kept it or your own code: the handshake is full, the
certificate is checked, nothing goes as 0-RTT, and `connection.handshake.resumption` says `FullHandshake(TicketNotOffered.WonUnderAnotherCheck)`. Discard the ticket then. A
verifier is compared by `equals`, so keep one instance for all connections to a server: with a new lambda each time no session is resumed. A ticket you
store as bytes loses its verifiers, which are code: under a check with verifiers it resumes only in the process that won it, as the object it was.

`QuicSessionStore.Supplied(cache)` keeps tickets in a `QuicSessionCache` of your own. Its calls suspend and run on a background dispatcher, never on a thread that carries
connections, so they may read a file or a key store. A connect waits 50 ms at most for the ticket, counted from its start and beside its other setup; a later one is handed back through
`restore`. A cache that is slow, or that throws, costs a connection its resumption and nothing else.

### Client certificates on a server

By default a server asks for no certificate and a client has none to send. To require mutual TLS, give the server the
authorities it trusts for clients and give each client its own identity and the authorities it trusts for the server.

```kotlin given="server: TlsIdentity, client: TlsIdentity, clientRoots: TrustedRoots, serverRoots: TrustedRoots"
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TrustedRoots

val tls = QuicTlsConfig.of(server).withClientAuth(ClientAuth.Required(clientRoots))
val options = QuicClientOptions.Default
    .withCertificateCheck(CertificateCheck.Required.Default.withRoots(serverRoots))
    .withClientIdentity(client)
```

Pass `tls` to `bindQuic` and `options` to `connectQuic`. The server refuses a missing or untrusted certificate during the
handshake, before it hands the connection to your code. A client can finish its part of TLS before it learns of that
refusal. Wait for the server's reply to know that it accepted an operation.

`TrustedRoots.systemAnd(pem)` for clients works on the JVM and Linux, where the system hands out its roots. On Apple and Android,
and for `TrustedRoots.System`, a server answers `QuicRefusal.Option.ClientAuth.SystemTrustNotUsed`.

With `ClientAuth.Optional` the server still refuses an untrusted certificate but **serves clients that send none**.
The handshake tells you which certificate the server saw, if any.

```kotlin given="connection: QuicConnection"
import com.ditchoom.quic.QuicPeerLeaf

when (val leaf = connection.handshake.peerLeaf) {
    is QuicPeerLeaf.Presented -> println("a client with the certificate ${leaf.sha256}")
    is QuicPeerLeaf.NotPresented -> connection.close() // no certificate: not authenticated
}
```

`Presented.sha256` identifies the leaf certificate. If a device rotates that certificate, check its association with the
device's long-lived key before granting access. With `ClientAuth.None`, `peerLeaf` is always `NotPresented` on a server.

Keep the client's PEM buffers or PKCS#12 store and password intact until all connects using them have returned, including
failure or cancellation. You may then clear them. Each connect gets its own TLS configuration. A client identity requires
the whole check of the server to be made within TLS, before the certificate leaves the client: roots of your own, with or
without pins, or a `PinnedKey`. A verifier, a certificate named by its hash, and on Apple and Android the system's roots
(alone or beside yours) are asked after the handshake, so with a client identity they are refused.

A client with an identity ignores automatic ticket storage and refuses an explicit ticket. A server requiring certificates
neither issues nor accepts tickets and refuses shared ticket keys and early data. These connections always use a fresh
handshake. Optional servers keep their existing resumption behavior. An engine unable to enforce required mode refuses
the bind with `QuicRefusal.Option.ClientAuth.RequiredNotEnforced`.

## Who moves a connection

Only a client moves a connection (RFC 9000 section 9). A server's address does not change, except at the one move its `preferred_address` asks for. So a client and a server
have a choice of their own, and neither has a word that the other could be given:

```kotlin
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.ServerMigration

val follows = QuicClientOptions.Default.withMigration(ClientMigration.WhenPossible) // the default
val stays = QuicClientOptions.Default.withMigration(ClientMigration.Never)
val lets = QuicServerOptions.Default.withMigration(ServerMigration.Allowed) // the default
val keeps = QuicServerOptions.Default.withMigration(ServerMigration.Forbidden)
```

`WhenPossible` moves the connection to the new network when its own goes, if moving is possible: the server has not forbidden it, the engine can do it, and the network
monitor can tell one network from another. There is no call that moves a connection by hand. When moving is not possible the connection does not end because of it: it keeps its
socket, probes it, and waits, as "When the connection moves to another network" says below. `Never` is the same wait, chosen. It sends nothing on the wire: the
`disable_active_migration` parameter tells the receiver not to use a new local address, and a server never does. A server that is `Forbidden` sends it, to tell its clients
not to move.

What the handshake settled is a fact on the connection, never a connect failure:

```kotlin given="connection: QuicConnection"
import com.ditchoom.quic.QuicMigration

when (connection.handshake.migration) {
    QuicMigration.Possible -> println("it can move to another network")
    QuicMigration.PeerForbids -> println("the peer sent disable_active_migration")
    QuicMigration.EngineCannot -> println("the engine cannot move a connection")
    QuicMigration.SwitchedOff -> println("this side chose never to move")
}
```

`Possible` says that moving is possible, not that something starts it. Where the network monitor cannot identify the link (the browser, Android without the permission to read the
network state) nothing reports a change, so only the loss of the socket moves the connection. Pass a monitor that can tell with `TransportConfig.withNetworkMonitor`. On a server the
same words are about the client that connected.

## When the connection moves to another network

When a client moves to a new local address (Wi-Fi to cellular, a new port), it opens a second socket, validates the path,
and carries on there. The socket it leaves is not closed on a clock: it stays open and is read, never written, so what the
server sent toward the old address before it followed the move still arrives. It is closed only when its own read fails for
good, when the connection is over, or when a further move needs its place (the client holds two sockets at most), and then
only after it was read empty. A report that a network is gone or changed shortens timers; it never closes the socket. Each
close but the last is recorded in the connection's flight as a `LeftClosed...` path step naming why; a close at the
connection's close point is told by the connection's own end.

**A documented limit.** A stock quiche server (Netty's QUIC codec, for one) does not resend what it sent to an address that
disappeared. If the old network is really gone, so that those datagrams never arrive on any socket the client holds, a
download that had data in flight toward it can stop: no client can recover bytes the server never sends again. This
library's own server resends them on the new path.

### What the system says about the network is a hint

A report that a network changed, was lost, or no longer has the socket's address never ends a connection. The report is
already old when the library acts on it, and data may still flow. It makes the connection react sooner: an immediate probe on
the socket it has, a shorter judgement of the path, a move to another network where `ClientMigration.WhenPossible` allows one.
Only the socket's own final error, the connection's close, the peer, or the idle timeout end a connection.

- A client that does not move on its own (`ClientMigration.Never`) that is told the route now leaves from
  another address keeps its socket, probes it at once, and waits. If the old address still works, the peer answers and nothing
  changed. If it does not, the idle timeout ends it as `Network.LocalAddressGone`. The same holds where the peer forbids
  migration: the move is refused, the socket stays, and it is probed.
- A connection that was opened on a network beside the system's own, because its config [allows only that one](../guides/choosing-the-network),
  stays on that radio and never sends on another network. When the platform reports the radio's network lost, it probes its socket at once. Once its path
  is silent, or its socket failed for good, it goes on from a new socket on the network the radio has now, the same one or the next one the radio joins, with
  `ClientMigration.WhenPossible`. While the radio has none it waits, until the idle timeout ends it as `Network.Lost`.
- A report that the socket's address is now on another network has the library open a new socket on the same address and a
  fresh port (never the old port: no address is shared with the old socket, on any platform). Nothing waits a round trip for
  it. When the old path is dark (the network was reported gone, or the path was read silent, and nothing has come back since),
  the connection moves at once: its data, what the outage lost included, leaves from the new socket in the same pass and the
  peer validates the path while it replies (RFC 9000 §9.2); if that path then fails validation, the connection goes back to
  the old socket and probes the new path again, and nothing ends. When the old path still answers, the new path is probed
  beside it and the old socket keeps carrying until the new one is validated. Either way the old socket is then left and
  drained as any left socket is. A refused new socket, or a
  connection that cannot move now (no spare connection id from the peer, the peer forbids migration), leaves the old socket
  carrying: the connection probes it at once and waits, and the flight records `ReopenKept`. Only the carrying socket's own
  final failure (`QuicSocketFault.ReopenRefused` when the report finds it closed) or the idle timeout end it afterwards.
- Any datagram from the peer shows the network is there: the reason an idle timeout gets goes back to the plain one
  (`TimedOut.Idle`).

## When the peer is silent

A connection ends when nothing arrived for its idle limit: 2 minutes, unless an end names another. The smaller of both ends' limits holds.

```kotlin given="short: IdleTimeout"
val patient = QuicClientOptions.Default.withIdleTimeout(IdleTimeout.Never)
val many = QuicServerOptions.Default.withIdleTimeout(short) // a server that lets go of vanished clients sooner
```

Each end counts from the last packet it received. A gap a little shorter than the limit can therefore end a connection whose peer still
sends. A server holds the memory of a client that vanished for the whole limit, so one with many clients that come and go names a shorter one.
`withKeepAlive` keeps a connection alive past the limit; its interval has to be shorter than the limit, or the connect is refused.
A handshake and a close have limits of their own (`withHandshakePolicy`, `withCloseLinger`), and so has each HTTP call (`HttpSettings.silence`).

### The peer has stopped answering

A connection whose network died says so long before its idle timeout ends it. `connection.answering` is a `StateFlow`:

```kotlin given="connection: QuicConnection"
import com.ditchoom.quic.PeerAnswering

connection.answering.collect { now ->
    when (now) {
        is PeerAnswering.Yes -> println("the peer answers")
        is PeerAnswering.NotSince -> println("no answer for ${now.since.elapsedNow()} on ${now.path.local}")
        is PeerAnswering.NotWatched -> Unit
    }
}
```

It turns to `NotSince` two to four seconds after the first question that nobody answered, once for each path that carries meanwhile (`since` stays the first question), and back to `Yes` with the
first answer. A connection that is idle waits for no answer, so it is not silent, and nothing is sent to find out. Where a second path is ready
(`QuicMultipath.OneSpare`) that one takes over, and nothing is told unless it is silent too. A server's connection, one on a channel you lent, and one that never moves are `NotWatched`.

### Which paths a connection has

`connection.stats()` has them, the one that carries first:

```kotlin given="connection: QuicConnection"
import com.ditchoom.quic.QuicStatsRead

val stats = connection.stats()
if (stats is QuicStatsRead.Read) {
    for (path in stats.stats.paths) println("${path.use} ${path.ends.network} ${path.ends.local}: ${path.roundTrip.expected}")
}
```

`QuicPathUse` is `Carries`, `Ready` (proven, and kept for later), `Waits` (asked, not answered yet) or `Left`. The round trip is `Measured`, or `Assumed` until the path has answered once.

## Error Handling

A connect, an open, a read, a write and a datagram send answer a typed result rather than throw. A connect, a read and a write answer an
`Outcome`, an open a `StreamOpen` and a datagram send a `DatagramSend`; what failed is a `Failure` with a `kind` in all of them.

Most code asks `connection.awaitEnd()`, which suspends until the connection has ended and answers the `End` every transport has, with its
`kind`. `connection.life()` has the exact `QuicConnectionEnd`, which a failed connect carries too. Match it as coarse as you need, and go to
one detail directly:

```kotlin given="end: QuicConnectionEnd"
when (end) {
    is QuicConnectionEnd.Closed.ByPeer.App -> println("the server said ${end.code}: ${end.reason}")
    is QuicConnectionEnd.Closed -> println("closed on purpose")
    is QuicConnectionEnd.Network.Gone -> println("the network went away")
    is QuicConnectionEnd.Network, is QuicConnectionEnd.TimedOut -> println("the connection was lost")
    is QuicConnectionEnd.Refused -> println("not allowed: ${end.describe()}")
    is QuicConnectionEnd.Crashed -> println("a bug, please report it: ${end.cause}")
}
```

| Group | Inside it | Details |
|---|---|---|
| `Closed` | `ByUs` | `App(error)`, `ServerStopped(notice)`, `LoopStopped`, `Released` |
| | `ByPeer` | `App(code, reason)`, `Protocol(error, frame, reason)` |
| `TimedOut` | | `Idle(localStall)`, `Handshake(progress)`, `NeverSent(waited, held)` |
| `Network` | `Gone` | `NoNetwork`, `AddressGone(ended)`, `NoPathLeft` |
| | | `SocketFailed(fault)`, `Unexplained` |
| `Refused` | `Certificate` | `Theirs(refusal)`, `Ours(alert, reason)` |
| | `BySystem` | `NoPermission(denial)`, `NothingSent(progress, refusal)` |
| | | `EarlyData(reason, change)` |
| `Crashed(cause)` | | |

The groups are closed for good, and [a new detail may come in any version](../core-concepts/error-handling.md#groups-are-closed-details-may-grow).
`end.quicError` is the error code alone, `NoError` for an end that names none, and `end.describe()` a log line.

- `ServerStopped(notice)` says whether the peer was told: `QuicCloseNotice.NotSent` when the server's drain bound passed first.
- `AddressGone(ended)` says what ended the connection after its address had gone: `QuicEndedAfter.IdleTime`, or `NoWayBack` at once.
- `NeverSent` is a connect whose timeout passed before its handshake sent anything: its `waited` says how long it waited, and its `held` the
  step that still held it, such as `SetupQueued(queued)` when it was still queued behind other connects' setups.
- `Crashed` is a defect: something threw inside the library, or in code of yours that runs inside a connection, such as a buffer factory.
  The trace and the flight recording say on which thread.

A connect or serve can answer a `QuicRefusal` for an option out of range, a platform limitation, an unusable identity or a
resource already in use. An attempt can open a local UDP socket before it loads the identity. If the identity fails to load,
the attempt closes that socket without sending a handshake.

Exceptions are for a call-site bug or a failure the library did not name:

- An operation made on a connection that had ended: `failureFacts()` answers for the exception as for a `TransportException`, and
  `connection.life()` says how the connection ended.
- **`IllegalArgumentException`**: **your** write handed the connection a buffer without native memory. Not a peer event: nothing was
  sent, the stream is untouched; fix the allocation (see [Buffers](#buffers-bufferpoolio)). The message says which write it was.
- **`IllegalStateException`**: a read on a stream a `QuicStreamReceiver` took, or a second taker of a connection's streams.

```kotlin given="stream: QuicStream, buffer: ReadBuffer"
stream.send.write(buffer).orReturn { why ->
    when (why) {
        is End.PeerReset -> println("the peer wants no more: ${why.code}")
        is End -> println("the stream is over: $why")
        else -> println("not sent: $why")
    }
    return Outcome.failed(why)
}
```

## Next Steps

- [HTTP/3 & WebTransport](../http3/intro) — protocols built on this stream model
