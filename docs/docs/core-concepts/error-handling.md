---
sidebar_position: 5
title: Error Handling
---

# Error Handling

A connect, a read and a write answer an `Outcome`: the value, or the `Failure` that says why there is none. Nothing a network does is thrown at you.
`SocketException` is the same set of failures as exceptions, for code that prefers them.

## Exception Hierarchy

These are the exceptions a `Failure` converts to (see [After the connect](#after-the-connect)).

```
sealed SocketException
├── sealed SocketClosedException          — connection is gone
│   ├── ConnectionReset                   — peer sent RST (ECONNRESET)
│   ├── BrokenPipe                        — wrote to closed peer (EPIPE)
│   ├── EndOfStream                       — clean EOF (peer closed gracefully)
│   ├── EndUnconfirmed                      — TLS connection ended without close_notify: data may be whole or cut short
│   └── General                           — closed, reason not categorized
├── sealed SocketConnectionException      — failed to connect
│   ├── Refused                           — nothing listening (ECONNREFUSED)
│   ├── NetworkUnreachable                — no route to network (ENETUNREACH)
│   └── HostUnreachable                   — no route to host (EHOSTUNREACH)
├── SocketUnknownHostException            — DNS resolution failed
├── SocketTimeoutException                — connect/read/write timed out
├── SocketIOException                     — generic I/O error (catch-all)
└── sealed SSLSocketException             — TLS/SSL errors
    ├── SSLHandshakeFailedException       — certificate or handshake failure
    └── SSLProtocolException              — other TLS protocol errors
```

## Connect failures are values

A connect never throws for a network outcome. It answers an `Outcome`: the socket (or the block's value), or the
`Failure` why there is no connection. The block form's failure is only the dial's.

```kotlin
val config = TransportConfig.Default.withTls(TlsConfig.Default)
ClientSocket.connect("example.com", 443, config) {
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
| `Unreachable(ConnectionFailureReason.Refused)` | nothing is listening on the target port |
| `Unreachable(ConnectionFailureReason.UnknownHost)` | the name has no address |
| `Unreachable(ConnectionFailureReason.Timeout)` | no answer within `TransportConfig.connectTimeout` |
| `Untrusted(rejection)` | the server's certificate chain or name was not trusted |
| `NoCommonProtocol(offered)` | TLS ALPN: the server speaks none of the protocols offered |
| `NotBound(port, why)` | `ServerSocket.bind`: the port could not be had |

## After the connect

A read or a write on an open socket answers an `Outcome` too. Its failure says how the stream ended or why the call gave up:

| Failure | When |
|---|---|
| `End.PeerFinished` | the peer closed the connection in order: the normal end of a stream |
| `End.PeerReset(code)` | the peer reset the connection |
| `End.Lost(why)` | the link went away and nobody ended it (`LossKind.NetworkGone`, `LossKind.IdleTimeout`, ...) |
| `End.WeClosed(code)` | this side closed the socket |
| `DeadlinePassed(bytesTaken)` | the read or write bound passed; the socket is still open for a read |

```kotlin given="socket: ClientSocket"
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
the bytes that arrived are read, reads fail with `End.Lost` and `LossKind.EndUnconfirmed` (`SocketClosedException.EndUnconfirmed` as an exception)
instead of the clean end. JVM, Android and Linux tell the two apart; Apple and Node do not. Closing a connection sends our own `close_notify` on JVM and
Android (after everything written, within the close's bound; not yet on Windows or with `-Dsocket.jvm.tcp=nio2`) and on Linux (one best-effort `SSL_shutdown` as the descriptor is freed);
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

## JVM Interop

On JVM and Android, `SocketException` extends `java.io.IOException` (via `PlatformIOException`), so existing `catch (e: IOException)` blocks will catch socket errors — matching standard Java convention.
