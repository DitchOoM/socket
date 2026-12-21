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
│                        AccessDenied (a setting, a policy or a restricted interface: NetworkAccess), OutOfMemory, DescriptorsExhausted, Unclassified
├── sealed UnknownHost — NoAddress, ResolveFailed
├── sealed Timeout     — Connect, Handshake, Read, Write, StreamOpen, Platform
├── sealed Resource    — OutOfMemory, DescriptorsExhausted outside a dial
├── sealed Tls         — TlsFault.*, NoApplicationProtocol, CertificateHashPinning, ServerCertificateRejected,
│                        ClientCertificateRejected, IdentityUnusable
└── sealed Io          — IoFault.*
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
| `Unreachable(TransportFailure.UnknownHost)` | the name has no address |
| `Unreachable(TransportFailure.Timeout.Connect)` | no answer within `TransportConfig.connectTimeout` |
| `Untrusted(rejection)` | the server's certificate chain or name was not trusted |
| `NoCommonProtocol(offered)` | TLS ALPN: the server speaks none of the protocols offered |
| `NotBound(port, why)` | `TcpListener.bind`: the port could not be had |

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
| **Linux** | `ECONNREFUSED` | `ECONNRESET` | `EPIPE` | `ETIMEDOUT` | `getaddrinfo` | OpenSSL |
| **JVM** | `ConnectException` | `IOException("reset")` | `IOException("Broken pipe")` | `SocketTimeoutException` | `UnknownHostException` | `SSLException` |
| **Node.js** | `ECONNREFUSED` | `ECONNRESET` | `EPIPE` | `ETIMEDOUT` | `getaddrinfo` | `ERR_TLS` |
| **Apple** | POSIX "refused" | POSIX "reset" | POSIX "broken pipe" | POSIX "timed out" | DNS error type | TLS error type |

On Apple, a connect that Network.framework holds in `waiting` or fails is first checked against the path's own unsatisfied reason
(`nw_path_get_unsatisfied_reason`). If the user turned off cellular, Wi-Fi or local-network access for the app, the connect ends at
once with `Connect.AccessDenied` naming `NetworkAccess.CellularData`, `WifiData` or `LocalNetwork`, not at its deadline. Any other
reason (none given, an inactive VPN) falls through to the POSIX mapping, where a connect's `EHOSTUNREACH` is `HostUnreachable`.
Network.framework gives no evidence of a restricted (expensive or constrained) interface, so Apple TCP does not report `InterfaceRestricted`.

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
`IoFault.Platform`, with the JDK's message as its detail. Nothing here is waiting for a change: the JDK does not hand over the Winsock
error number, so the text of the fixed table and the exception's type are all there is to read.

## JVM Interop

On JVM and Android, `SocketException` extends `java.io.IOException` (via `PlatformIOException`), so existing `catch (e: IOException)` blocks will catch socket errors — matching standard Java convention.
