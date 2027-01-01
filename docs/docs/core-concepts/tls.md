---
sidebar_position: 3
title: TLS/SSL
---

# TLS/SSL

Socket supports TLS/SSL encrypted connections on all platforms. TLS is enabled by the `TlsConfig` that is the second argument of `connectTcp`; clear text is `ClientTls.Plaintext`, written out.

## Client TLS

```kotlin
val tlsConfig = TlsConfig.Default
val response: Outcome<String, Failure> =
    connectTcp(Dial("example.com", 443), tlsConfig) {
        write { writeText("GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n") }
            .fold({ read { readString() } }, { Outcome.failed(it) })
    }.orReturn { return Outcome.failed(it) }  // NotOpened, Untrusted or NoCommonProtocol
```

The socket closes when the block returns, throws or is cancelled.

## The server's name

The certificate must be for the host you dialled. That is decided by the connection's own `TlsConfig` and by nothing else. On Android, the
JVM and Node.js the library checks the name itself, by one rule, for TLS over TCP (`connectTcp`, the HTTP client, the OkHttp adapter) and on the JVM
and Android for QUIC, before the first byte of yours goes out. A session is
resumed only by a connection to the same host that makes the same checks. What is set for the whole process does not switch it off:
not `HttpsURLConnection.setDefaultHostnameVerifier { _, _ -> true }`, and not another function in Node's `tls.checkServerIdentity`. The platform's
other checks (the chain, pins, Android's network security configuration) are made as well. On Apple platforms and native Linux the system's TLS and
BoringSSL check the name.

| Certificate | Accepted for |
|---|---|
| a DNS name in the subject alternative names | that name, in any case |
| `*.example.com` | one label under it: `a.example.com`, not `example.com` or `a.b.example.com` |
| `*.local`, `api*.example.com` | nothing: a wildcard is a whole first label, over two labels or more |
| an IP address in the subject alternative names | that address, dialled as an address |
| only a common name | nothing |

An internationalized name is compared in its ASCII form (`xn--...`). A certificate for another name ends the connect as `Untrusted`, with
`ChainFault.NameMismatch`; on Android, the JVM and Node.js its text says the name asked for and the names the certificate has.

To connect to a server whose certificate has another name, say so for that connection. The chain is still checked:

```kotlin
import com.ditchoom.transport.tls.InsecureTlsApi // beside CertificateCheck, HostnameCheck and the other TLS types

@OptIn(InsecureTlsApi::class) // the name is not checked
val anyName = TlsConfig.Default.withCertificateCheck(CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped))
connectTcp(Dial("printer.local", 8443), anyName) { }
```

## A client certificate and the check of the server

A client that shows a certificate (`TlsConfig.withClientIdentity`) tells the server who it is, so it goes out only once the server has passed the
whole `CertificateCheck`. **Node.js has one exception.** Node finishes the handshake before a verifier that suspends has answered: a server that such a
verifier refuses has already seen the client's certificate, and so the name in it, but never the private key or any data. A verifier that answers
without suspending, the chain, the name, the pins and the hashes are all asked in time. See [Node.js](./tls-support-matrix#nodejs).

## Platform Implementations

| Platform | TLS Implementation |
|----------|-------------------|
| JVM/Android | `SSLEngine` wrapping NIO sockets |
| Apple | Network.framework (native TLS in `NWConnection`) |
| Linux Native | BoringSSL (statically linked) |
| Node.js | Node.js `tls` module |

## Streaming over TLS

TLS is a transparent layer: all streaming patterns work identically over encrypted connections:

```kotlin
val tlsConfig = TlsConfig.Default
val ended: Failure =
    connectTcp(Dial("broker.example.com", 8883), tlsConfig) {
        write { writeText("SUBSCRIBE events\n") }
            .fold({ readEach { println(readString()) } }, { it })
    }.orReturn { return Outcome.failed(it) }
```

To decompress what arrives, copy each read out of its block and pass it to `decompress` from `buffer-compression`; see
[TCP Connection](./tcp-connection#compression).

## Opening on an owner

The TLS setting is an argument of the connect you open with. A graceful end sends `close_notify` first; an immediate end, or a handler that throws under `OnThrow.Cut`, resets the connection and sends none:

```kotlin
connectionScope(TransportConfig.Default) {
    val socket = connectTcp(Dial("example.com", 443), TlsConfig.Default).orReturn { return@connectionScope Outcome.failed(it) }
    // ... use socket ...
}
```
