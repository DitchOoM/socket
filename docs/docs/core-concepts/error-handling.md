---
sidebar_position: 5
title: Error Handling
---

# Error Handling

All socket errors are thrown as subtypes of the `SocketException` sealed hierarchy. This lets you catch errors at the granularity you need — broad categories or specific failure modes.

## Exception Hierarchy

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
ClientSocket.connect("example.com", 443, TransportConfig.Default.withTls(TlsConfig.Default)) {
    writeString("GET / HTTP/1.1\r\nHost: example.com\r\n\r\n")
    readString()
}.fold(
    { response -> println(response) },
    { why ->
        when (why) {
            is Unreachable -> println("cannot connect: ${why.why}")      // refused, no route, unknown host, timed out
            is Untrusted -> println("certificate refused: ${why.why}")   // ServerCertificateRejection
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

Reads and writes on an open socket still throw the `SocketException` family described below.

### End of Stream

Thrown when the peer closes the connection gracefully and you attempt to read:

```kotlin
try {
    val data = socket.read()
} catch (e: SocketClosedException.EndOfStream) {
    println("Peer closed the connection")
}
```

### TLS Ends That Are Not Confirmed

Over TLS, a peer ends its stream with `close_notify`. A connection that ends without it may have been cut short or not, so once
the bytes that arrived are read, reads fail with `SocketClosedException.EndUnconfirmed` (`End.Lost` with
`LossKind.EndUnconfirmed` from the scoped reads)
instead of the clean end. JVM, Android and Linux tell the two apart; Apple and Node do not.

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
