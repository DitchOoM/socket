---
sidebar_position: 5
title: Error Handling
---

# Error Handling

A connect, a read and a write answer an `Outcome`: the value, or the `Failure` that says why there is none. Nothing a network does is thrown at you.
`TransportException` carries the same failures as an exception, for code that prefers them: `exception.failure` is the leaf, and every leaf says
its `state`, `cause` and `retry`.

## Exception Hierarchy

These are the exceptions a `Failure` converts to (see [After the connect](#after-the-connect)).

```
sealed TransportFailure : FailureFacts          — one tree, coarse to fine; thrown inside the final TransportException
├── sealed Closed      — the connection is gone
│   ├── ConnectionReset, BrokenPipe, EndOfStream
│   ├── EndUnconfirmed — TLS connection ended without close_notify: data may be whole or cut short
│   ├── LinkLost       — nobody ended it: the OS gave up on a silent peer (LossKind.PeerUnanswered) or destroyed the socket (DestroyedByOs)
│   └── ClosedFault.*  — closed by this side, not connected, loop stopped, ...
├── sealed Connect     — no connection was made: Refused, NetworkUnreachable, HostUnreachable, ResetWhileConnecting,
│                        LinkLost (the OS destroyed the socket while connecting: LossKind), AccessDenied (a setting or a policy of this host: NetworkAccess), OutOfMemory, DescriptorsExhausted,
│                        OsTimedOut (the system's TCP gave up connecting), NoLocalPort (no local port to connect from),
│                        NotAllowed (the config's DialCheck refused every address: DialRefusal), Unclassified
├── sealed Listen      — AddressInUse(port), AddressNotLocal, PermissionDenied(port): a bind or listen that failed
├── sealed UnknownHost — NoAddress, ResolveFailed
├── sealed Timeout     — Connect, CheckingAddress (the config's DialCheck did not answer in time), Handshake, Read, Write, StreamOpen
├── sealed Resource    — OutOfMemory, DescriptorsExhausted outside a dial
├── sealed Tls         — TlsFault.*, NoApplicationProtocol, CertificateHashPinning, ServerCertificateRejected,
│                        ClientCertificateRejected, IdentityUnusable
└── sealed Io          — IoFault.*: CallRejected(operation, code), Unmapped(site, code) and the rest
```

Each leaf sets all three facts, so a caller decides without knowing the leaf:

```kotlin skip="the shape of the real types, shown for reading"
when (val failure = exception.failure) {
    is TransportFailure.Connect.Refused -> showNothingListening(failure.dialed)
    else -> when (failure.retry) {
        FailureFacts.Retry.Transient -> backoffAndRedial()
        FailureFacts.Retry.OnNetworkChange -> waitForNetworkOrBackoff()
        is FailureFacts.Retry.PeerSaid -> followThePeer(failure.retry)
        FailureFacts.Retry.NotAsIs -> giveUp(failure.cause)
    }
}
```

`exception.failureFacts()` answers `FactsOf.Ours(failure)` for any module's exception (`TransportException`, `TcpException`) and
`FactsOf.NotOurs` for anything else, a `CancellationException` included.

## Connect failures are values

A connect never throws for a network outcome. It answers an `Outcome`: the socket (or the block's value), or the
`Failure` why there is no connection. The block form's failure is only the dial's.

```kotlin
val tlsConfig = TlsConfig.Default
connectTcp(Dial("example.com", 443), tls = tlsConfig) {
    write { writeText("GET / HTTP/1.1\r\nHost: example.com\r\n\r\n") }
        .fold({ read { readString() } }, { Outcome.failed(it) })
}.fold(
    { response -> println(response) },
    { why ->
        when (why) {
            is Unreachable -> println("cannot connect: ${why.why}")      // refused, no route, unknown host, timed out
            is Untrusted -> println("certificate refused: ${why.why}")   // PeerCertificateRejection
            is NoCommonProtocol -> println("no ALPN in common: ${why.offered}")
            else -> println(why)
        }
    },
)
```

| Failure | When |
|---|---|
| `Unreachable(TransportFailure.Connect.Refused)` | nothing is listening on the target port |
| `Unreachable(TransportFailure.UnknownHost)` | the name came to no address; [why](#why-a-name-came-to-no-address) is in the case |
| `Unreachable(TransportFailure.Timeout.Connect)` | no answer within `TransportConfig.connectTimeout` |
| `Unreachable(TransportFailure.UnknownHost.ResolveFailed)` with `ResolveFailure.TimedOut` | the resolver gave no address within `TransportConfig.connectTimeout`: TCP, QUIC and `connectUdp` |
| `Unreachable(TransportFailure.Connect.NotAllowed)` | the config's [dial check](../guides/connecting-to-untrusted-addresses) allowed no address of the target |
| `Untrusted(why)` | the server's certificate chain, name or pin was not trusted. It fails the dial; a session with a reconnect plan [dials on](#a-server-that-is-not-trusted) |
| `NoCommonProtocol(offered)` | TLS ALPN: the server speaks none of the protocols offered. It fails the dial; a session with a reconnect plan dials on, more and more slowly, up to every 10 minutes |
| `NotBound(port, why)` | `TcpListener.bind`: the port could not be had |

### Why a name came to no address

`UnknownHost.ResolveFailed(name, why)` says what the resolver said, and no more:

| `ResolveFailure` | What it says |
|---|---|
| `Unexplained` | no address, and not why. The systems' own resolvers have the same words for a name that does not exist and for a DNS server that fails |
| `NotFound` | the name does not exist: from a resolver of your own (`NameResolution.Via`) that can tell |
| `TimedOut` | no answer in time |
| `NotAsked` | the name was never asked for: 16 other names were being looked up, none with an answer yet, until this connect's time was up |
| `NoNetwork` | the device has no route out |
| `Os(code)`, `Unsupported` | another error of the system; a platform without a resolver |

`retry` is `Transient` for `NotAsked`, as the lookups in the way end, and `OnNetworkChange` for the others.

On Android, the JVM and Linux, connects to one name at the same time on one network share its lookup, so a DNS server that is gone holds one
thread for that name and not one for each connect. After a move to another network a connect gets a lookup of its own.

### A server that is not trusted

What answers with a wrong certificate may not be your server: the login page of a hotel's or a plane's network answers in its place. So
`Untrusted` ends a single connect, and not a session with a reconnect plan (`Reconnect.Default`, or `Reconnect.with(Reconnect.Exponential)`):

- your protocol sends nothing to that server, because no connection was made;
- the session dials again after 30 to 60 seconds, then half as often each time, down to every 5 to 10 minutes;
- with `TransportConfig.withNetworkMonitor()` it dials at once when it is on another network. Only Android also tells when the login page lets you through on
  the same network. Linux, Apple, the JVM on a desktop and Node do not: there the session finds out at its next dial;
- `session.dialNow()` dials at once: call it when the user comes back from the login page or presses "try again". It does nothing while a link is up. On the
  same network such a dial, and one for a hint of the network, is made at most every 15 seconds;
- each time, `SessionState.Waiting.last` is the `Untrusted` with its reason, and the observer hears it as a `Level.Problem`. A pinned certificate that does not match
  is told the same way: it may be a login page, and it may be an attack.

A pinned certificate that did match and that pinning does not allow (valid for more than 14 days, not ECDSA P-256) ends the session: only another pin helps. So does a
server you verified that refuses your client certificate. A login page that answers in plain HTTP where TLS was expected presented no certificate, so it is `Untrusted` too
(`PeerCertificateRejection.NoPeerCertificate`) on the JVM, Android, Linux and Node. Apple's system does not tell that answer from a server with no TLS version in common: both are
`Unreachable` there, and are dialed again more and more slowly, up to every 10 minutes.

Calls you make on the session wait meanwhile, and are sent on the next connection. **A call whose caller stopped waiting may still be sent then**: it depends on the
protocol (see the release notes of 5.0.0-alpha13), so do not repeat a call that must not run twice only because you gave up on it. What waits is bounded by `Limits.maxInFlightOps` and, for a protocol
that says how much each call holds (`Op.sendBytes`), by `Limits.maxQueuedSendBytes`.

To end the session at the first server that is not trusted, give it a plan of your own:

```kotlin top
import com.ditchoom.sansio.*
import com.ditchoom.transport.Untrusted

@OptIn(ExperimentalSansIoApi::class)
val endsWhenUntrusted: Reconnect =
    Reconnect.with { end, attempt, now ->
        if (end is Untrusted) ReconnectDecision.GiveUp else Reconnect.Exponential.decide(end, attempt, now)
    }
```

### Why a QUIC connect to a closed port ends in a timeout

A TCP connect to a closed port is refused at once: the peer's kernel answers with a reset. UDP has no such answer. A closed UDP port may produce an ICMP "port unreachable" message, and that message is unauthenticated: anyone on the path can forge it, and a port that is closed now may be open a moment later. A network signal is a hint here, never a verdict, so `connectQuic` does not end the connect on it. A QUIC connect to a closed port therefore ends as `Unreachable(TransportFailure.Timeout.Handshake)`, once `TransportConfig.connectTimeout` has passed.

The hint still does one useful thing. When a name has several addresses and the attempt on one of them hears port-unreachable, the next address starts at once instead of after the attempt delay (RFC 8305 section 5). The first attempt keeps running. When no address is left to start, the hint changes nothing, and the connect keeps its own time limit.

A named-module or JDK 17 application also meets two setup refusals, which name what to add: `QuicRefusal.Platform.NativesMissing` (the natives artifact) and `QuicRefusal.Platform.NativeAccessClosed` (the `--add-opens java.base/java.nio=<module>` flag; on the class path `ALL-UNNAMED`). UDP answers the second as `DatagramRefusal.NativeAccessClosed`, with the same flag text.

## After the connect

A read or a write on an open socket answers an `Outcome` too. Its failure says how the stream ended or why the call gave up:

| Failure | When |
|---|---|
| `End.PeerFinished` | the peer closed the connection in order: the normal end of a stream |
| `End.PeerReset(code)` | the peer reset the connection |
| `End.Lost(why)` | the link went away and nobody ended it (`LossKind.NetworkGone`, `LossKind.IdleTimeout`, ...) |
| `End.WeClosed(code)` | this side closed the socket |
| `DeadlinePassed(bytesTaken)` | the read or write bound passed; the socket is still open for a read |

```kotlin given="socket: TcpConnection"
socket.read { readString() }.fold(
    { text -> println(text) },
    { why ->
        when (why) {
            End.PeerFinished -> println("Peer closed the connection")
            is DeadlinePassed -> println("nothing arrived in time")
            else -> println("read failed: $why")
        }
    },
)
```

To throw instead, convert the failure: `why.asReadException(deadline)` and `why.asWriteException(deadline)` answer the matching `SocketException`.

### TLS Ends That Are Not Confirmed

Over TLS, a peer ends its stream with `close_notify`. A connection that ends without it may have been cut short or not, so once
the bytes that arrived are read, reads fail with `End.Lost` and `LossKind.EndUnconfirmed` (`TransportFailure.Closed.EndUnconfirmed` as an exception)
instead of the clean end. JVM, Android and Linux tell the two apart; Apple and Node do not. Closing a connection sends our own `close_notify` on JVM and
Android (after everything written, within the close's bound, on every OS) and on Linux (one best-effort `SSL_shutdown` as the descriptor is freed);
an aborted or failed connection sends none, so the peer sees a cut, not a finished stream.

Once this side has asked to close, the end is ours: a read that was waiting, or one that comes after, answers `End.WeClosed` even when the peer's cut
arrives while the close_notify is still being said. An end the reads had already seen stays what it was.

## Platform Mapping

Each platform maps its native errors to the same sealed hierarchy:

| Platform | Connection Refused | Connection Reset | Broken Pipe | Timeout | DNS Failure | TLS Error |
|---|---|---|---|---|---|---|
| **Linux** | `ECONNREFUSED` | `ECONNRESET` | `EPIPE` | `ETIMEDOUT` (at a connect: `Connect.OsTimedOut`) | `getaddrinfo` | OpenSSL |
| **JVM** | `ConnectException` | `IOException("reset")` | `IOException("Broken pipe")` | `SocketTimeoutException` | `UnknownHostException` | `SSLException` |
| **Node.js** | `ECONNREFUSED` | `ECONNRESET` | `EPIPE` | `ETIMEDOUT` | `dns.lookup` (`ENOTFOUND`, `EAI_AGAIN`) | `ERR_TLS` |
| **Apple** | POSIX "refused" | POSIX "reset" | POSIX "broken pipe" | POSIX "timed out" | DNS error type | TLS error type |

On Node.js the name is resolved by this library (`dns.lookup(host, { all: true, verbatim: true })`, the call net.js makes for its own
`autoSelectFamily`) and the addresses are raced by the same `connectRace` as on every other platform (RFC 8305 sections 4 and 5, the
configured `ConnectPacing`). Every attempt dials one literal address with `autoSelectFamily: false`, so Node's own per-attempt timer
(`net.js:1800-1805`), its `AggregateError` and `ERR_SOCKET_CONNECTION_TIMEOUT` (error-map rows N5 aggregate and N16) no longer occur: a
connect's deadline is `Timeout.Connect`, a refusal on every address is `Connect.Refused`, and a lookup failure is `UnknownHost`
(`ENOTFOUND` and `ENODATA` are `Unexplained`, `EAI_AGAIN` and `ETIMEOUT` are `TimedOut`). TLS still sends the host name as `servername`.

On Apple, a connect that Network.framework holds in `waiting` or fails is first checked against the path's own unsatisfied reason
(`nw_path_get_unsatisfied_reason`). If the user turned off cellular, Wi-Fi or local-network access for the app, the connect ends at
once with `Connect.AccessDenied` naming `NetworkAccess.CellularData`, `WifiData` or `LocalNetwork`, not at its deadline. Any other
reason (none given, an inactive VPN) falls through to the POSIX mapping, where a connect's `EHOSTUNREACH` is `HostUnreachable`.
A restricted (expensive or constrained) interface is reported as the denied `CellularData` or `WifiData`; there is no separate value.
A firewall's ICMP admin-prohibited is not told from other failures by any platform (Linux IPv4: `EHOSTUNREACH`, Linux IPv6: `EACCES`,
XNU: `ECONNREFUSED`), so `NetworkAccess` has no value for it.

### The OS destroys a socket while it connects

`Connect.LinkLost(dialed, kind, platform)` is the connect-time twin of `Closed.LinkLost`: the operating system destroyed the socket
before the connection was made, for the same `LossKind` (`DestroyedByOs`, such as Android dropping the sockets of a removed address).
Nothing was sent; `retry` is `OnNetworkChange`. The `cause` is derived from `kind`, never stored beside it: `DestroyedByOs` is `Local`
(this device's system ended it), `PeerUnanswered` and every other kind is `Network`; `Closed.LinkLost` does the same. It is `ECONNABORTED` at a connect on Linux, Android, the JVM and
Node (Windows included: `WSAECONNABORTED`), and `EBADF` from an Apple defunct socket. A connect's `ETIMEDOUT` and `ECONNREFUSED` are unchanged.

### JVM: the errno behind a message, in any language

The JDK builds a socket exception's message from the C library's `strerror(errno)` plus a fixed suffix, and the JVM sets the
process locale at start, so on Linux with glibc, a non-English `LC_MESSAGES` and the libc catalogs installed, the text is
translated. On a Linux JVM the library asks the same libc, once and lazily, for the text of each errno it has a rule for (through
`tcp-natives`: FFM on JDK 21 and newer, JNI before) and matches the message prefix against them, so `Connect.Refused`,
`ConnectionReset`, `LinkLost` and the rest hold in any language. Android (bionic) and macOS have English-only `strerror`, so
the English words are exact there. If a Linux JVM cannot load the natives (the `tcp-natives-<host>` artifact is missing), the
English words are still tried, and an error that is then not recognised says "errno table unavailable" in its detail.

Windows: TCP runs on the same owned selector loop over `SocketChannel` as on Linux, and the JDK words a Windows socket error one
of two ways. Connect, finishConnect and shutdown build the message from a fixed English table inside the JDK (`NET_ThrowNew`,
`winsock_errors`), the same in every display language, and a read that meets `WSAECONNRESET` is the fixed `"Connection reset"`,
and a write the fixed `"Connection reset by peer"`. Those texts are read: `ConnectionReset`, `NetworkUnreachable` (a connect's
`"Network is unreachable: connect"`), `LinkLost` (`"Software caused connection abort"`, `"Host is down"`) and the rest hold in
any language. Every other read, write, accept and close error is worded by the system (`FormatMessage`), in the user's language: no
phrase of it is read, and an error the exception's type does not name (`ConnectException`, `NoRouteToHostException`) is
`IoFault.Unmapped` (the exception's class as its code, the JDK's message as its detail). Nothing here is waiting for a change: the JDK does not hand
over the Winsock error number, so the text of the fixed table and the exception's type are all there is to read. At a bind the fixed
table's `"Address already in use"`, `"Cannot assign requested address"` and `"Permission denied"` are read (`Listen.*`).

### Bind failures: `Listen`

A server that cannot bind or listen fails with a `Listen` leaf (inside `NotBound` from `bindTcp`), by the platform's errno or code, never by
its words: `AddressInUse(port)` (`EADDRINUSE`: it may be free later, `retry` is `Transient`), `AddressNotLocal` (`EADDRNOTAVAIL`: the address is
not assigned to this host, `retry` is `OnNetworkChange`) and `PermissionDenied(port)` (`EACCES`: a reserved port without the privilege, or a
security module; `retry` is `NotAsIs`). All three are `NeverOpened` and `Local`. A connect that finds no local port to connect from
(`EADDRNOTAVAIL` at a connect: the ephemeral range is used up) is `Connect.NoLocalPort`, and one the system's own TCP gave up on
(the SYNs went unanswered, `ETIMEDOUT` at a connect) is `Connect.OsTimedOut`, which is not `Timeout.Connect`: that is the deadline you set.

### What no row names: `CallRejected` and `Unmapped`

No leaf is a catch-all with guessed facts. A platform code with no row is `IoFault.Unmapped(site, code, platform)`: `site` is the call
(`SocketOperation.Connect`, `Read`, `Write`, `Accept`, `Listen`, `Shutdown`, `Open`), `code` is the raw `PlatformCode` (`Errno`, `Nw`,
`Node`, or `Jdk` for a JDK exception that carries none) and `platform` is the platform's words, diagnostic only. Its `cause` is `Cause.Unknown`,
its `retry` is `NotAsIs`, and its `state` follows the site. A field report that names the code gets it a row in the next release.
`IoFault.CallRejected(operation, code)` is the platform refusing a call because of how this library made it (an operation before the connect
finished, a bad argument to our own call): `Cause.Defect`, `NotAsIs`.

## JVM Interop

On JVM and Android, `SocketException` extends `java.io.IOException` (via `PlatformIOException`), so existing `catch (e: IOException)` blocks will catch socket errors — matching standard Java convention.
