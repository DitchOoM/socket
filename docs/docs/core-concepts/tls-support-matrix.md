---
sidebar_position: 4
title: TLS Support Matrix
---

# TLS Support Matrix

This document details the TLS/SSL support levels across different platforms in the Socket library.

## Platform Compatibility

| Feature | JVM/Android | Linux | macOS/iOS | Node.js | Browser |
|---------|-------------|-------|-----------|---------|---------|
| TLS Connections | ✅ | ✅ | ✅ | ✅ | ❌ WebSocket only |
| TLS 1.2 | ✅ | ✅ | ✅ | ✅ | N/A |
| TLS 1.3 | ✅ | ✅ | ✅ | ✅ | N/A |
| SNI (Server Name Indication) | ✅ | ✅ | ✅ | ✅ | N/A |
| Certificate Validation | ✅ Default | ✅ Configurable | ✅ Configurable | ✅ Configurable | N/A |
| Hostname Verification | ✅ | ✅ | ✅ | ✅ | N/A |
| Session resumption | ✅ | ✅ | TLS 1.2 only | ✅ | N/A |
| Client certificate (mTLS, `TlsConfig.withClientIdentity`) | ✅ | ✅ | ✅ | ✅ TLS 1.3 only | N/A |
| TLS on a TCP server (`bindTcp(at, TlsServerConfig)`) | ✅ | ✅ | ✅ `ClientAuth.None` / `Required` (not `Optional`) | ✅ | N/A |

## TLS Configuration

TLS is the `tls` argument of `connectTcp`, a `TlsConfig`; the connected socket reports what was negotiated in
`tls` (`Tls.Negotiated(alpn, version, resumption)` or `Tls.None`):

```kotlin
val tlsConfig = TlsConfig.Default
val negotiated = connectTcp(Dial("example.com", 443), tlsConfig) {
    tls as Tls.Negotiated
}.orReturn { return Outcome.failed(it) }
```

`resumption` says whether the handshake resumed an earlier session, and from what:

| Platform | What it reports |
|----------|-----------------|
| JVM / Android | `Full`; `Ticket` (TLS 1.3); `Resumed` (TLS 1.2, ticket or session id not told apart); `Unreported` when the session was made in the millisecond the handshake began |
| Linux (BoringSSL) | `Full`, `Ticket` or `SessionId` |
| Node.js | `Full`, `Ticket` or `SessionId` |
| Apple (Network.framework) | `Unreported`: its metadata says nothing of resumption |

### Available Options

| Option | Default | Description |
|--------|---------|-------------|
| `certificateCheck` | `CertificateCheck.Required.Default` | `Required(hostname)`: the chain must lead to a trusted root and be unexpired, and the name is checked unless `hostname` is `HostnameCheck.Skipped`. `Skipped`: any certificate is accepted (testing only) |
| `applicationProtocols` | none | ALPN protocols offered, most preferred first |
| `clientIdentity` | none | A `TlsIdentity` (PEM or PKCS#12) presented to a server that asks for a certificate. It goes only to a server whose certificate passed `certificateCheck`; on Node.js a verifier that suspends is the exception, and it is offered only over TLS 1.3 (see [Node.js](#nodejs)). An identity that cannot be used answers `TransportFailure.Tls.IdentityUnusable`. On Apple both forms are built in process memory (PKCS#12 with `SecPKCS12Import` and `kSecImportToMemoryOnly`; PEM, an RSA or EC key, with `SecKeyCreateWithData` and `SecIdentityCreate`): no keychain is read or written |

```kotlin
// Chain checked, name not
@OptIn(InsecureTlsApi::class)
val anyName = TlsConfig.Default.withCertificateCheck(CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped))
// Nothing checked (a self-signed or expired certificate is accepted)
@OptIn(InsecureTlsApi::class)
val anything = TlsConfig.Default.withCertificateCheck(CertificateCheck.Skipped)
```

A name check without a certificate check is not expressible: an unverified certificate names whatever its sender chooses.

### Presets

For convenience, presets are available on `TlsConfig`:

```kotlin
// Production: TLS with all validation enabled
val strictOptions = TlsConfig.Default

// Development/Testing: TLS with validation disabled
@OptIn(InsecureTlsApi::class)
val devOptions = TlsConfig.Insecure

// TLS on top of other settings: each is its own argument of connectTcp
val custom = connectTcp(Dial("example.com", 443), TlsConfig.Default) { }
```

**Warning:** Only use `TlsConfig.Insecure` for development and testing. Never use in production.

### `@InsecureTlsApi`

What switches a check off, wholly or for the name, needs an opt-in, or the code does not compile: `TlsConfig.Insecure`, `CertificateCheck.Skipped`,
`CertificateCheck.VerifiersOnly` and `HostnameCheck.Skipped`, for TCP and QUIC alike. Tests against a server of your own opt in once, in the build file:

```kotlin skip="Gradle build script"
kotlin {
    sourceSets.matching { it.name.endsWith("Test") }.configureEach {
        languageSettings.optIn("com.ditchoom.transport.tls.InsecureTlsApi")
    }
}
```

In a project for one platform it is `kotlin { compilerOptions { … } }` of the test compilation, or `@OptIn(InsecureTlsApi::class)` on the function.

The marker is the Kotlin compiler's. Java code sees nothing of it, and a library between can opt in itself and hand an insecure value to an app that
never did. `VerifiersOnly` has the marker because your verifiers alone decide there, and one that accepts everything is as open as `Skipped`.

## Platform Implementation Details

### JVM/Android

- **Implementation**: `SSLEngine` wrapping NIO sockets
- **Trust Store**: Uses system trust store (`cacerts`)
- **Certificate Validation**: Enforced by default via `SSLContext`
- **Hostname Verification**: The library's own check, on every handshake and resumed session, beside the platform's (see [The server's name](./tls#the-servers-name))

### Linux Native

- **Implementation**: BoringSSL (statically linked)
- **Trust Store**: System CA certificates (`/etc/ssl/certs/`, `/etc/pki/tls/certs/`)
- **Certificate Validation**: Every part of `certificateCheck` is made in the handshake, before a client certificate leaves; the handshake waits for the app's verifiers and no thread does (`SSL_CTX_set_custom_verify`)
- **SNI**: Configured via `SSL_set_tlsext_host_name()`

Supported CA certificate locations:
- `/etc/ssl/certs/ca-certificates.crt` (Debian/Ubuntu)
- `/etc/pki/tls/certs/ca-bundle.crt` (RHEL/Fedora/CentOS)
- `/etc/ssl/ca-bundle.pem` (OpenSUSE)
- `/etc/ssl/cert.pem` (Alpine/Arch)

### Apple (macOS/iOS)

- **Implementation**: Network.framework (`NWConnection` with `NWProtocolTLS`)
- **Trust Store**: System Keychain
- **Certificate Validation**: `SecTrustEvaluateWithError` in a verify block; without the name check, against the SSL policy with no host name. `Skipped` turns peer authentication off
- **SNI**: The hostname, also when `NameResolution.Via` resolved it
- **Session resumption**: TLS 1.2 only. Network.framework keeps sessions by address, so a connection whose name `NameResolution.Via` resolved resumes none

#### QUIC on Apple

QUIC and HTTP/3 bring their own TLS 1.3 (quiche's BoringSSL), but with Kotlin/Native on macOS, iOS, tvOS and watchOS the **system** judges the server's
certificate chain, as it does for TCP:

- **What counts.** Apple's roots, those an administrator or MDM installed, and those the user added; on macOS that is the keychain with its trust
  settings, so a certificate marked "Never Trust" is refused. Apple's own rules for a server certificate apply too (how long it may be valid, certificate
  transparency for public authorities, revocation), and the certificate has to name the server.
- **A refusal** is `Untrusted` with `TrustFailure.Chain(PeerCertificateRejection.UntrustedBySystem)`; its `failure` has the system's own code and text.
- **When.** After the QUIC handshake and before your block runs. The system's trust daemon answers in another process: about 10 ms for the first question of a program
  and half a millisecond after that (measured on one Mac). No thread is held while it works.
- **Network.** The system may fetch an intermediate certificate the server did not send, or ask about revocation. Such a wait counts against the connect's own bound
  (`TransportConfig.withConnectTimeout`); past it the connect fails as one that timed out, and a later answer is dropped.
- **Programs without a login session** (started over ssh, by `launchd`): the system is asked the same way. A root *user's* daemon sees the system
  keychain and the administrator's trust settings, not what a user added for themselves.
- **Your own roots or pins.** `CertificateCheck.Required.Default.withRoots(roots)` with `TrustedRoots.only(pem)`, `PinnedKey` and `ShortLivedCertificate` do not ask the
  system: BoringSSL checks the chain or the key in the handshake, and a hash is compared after it. With `TrustedRoots.systemAnd(pem)` the system judges by its roots and yours, and a pin beside it is
  looked for on the path that the system checked.

On the JVM on macOS a QUIC client uses the JVM's trust store, not the keychain.

### Node.js

- **Implementation**: Node.js `tls` module
- **Trust Store**: System CA store or bundled Mozilla CA bundle
- **Certificate Validation**: Every `CertificateCheck`. Node judges the chain; the name, the pins, the hashes and the verifiers are the library's. A pin beside a chain counts only on the path the library walks itself, signature by signature, to a root of the check
- **Roots**: `TrustedRoots.only` with an authority that another one signed needs Node 20.18 or 22.9; on older Node such a server is refused. A process started with `--use-openssl-ca` (or with `--use-system-ca` on a Node without `tls.getCACertificates`), on a host without a CA bundle the library knows, trusts roots that Node does not list: a check that has to know them (a pin beside the system's roots, `TrustedRoots.systemAnd`, a PKCS#12 client identity) answers `TlsFault.SystemRootsNotListed` before anything is dialled
- **Hostname Verification**: The library's own check, on every full handshake, in place of `tls.checkServerIdentity` (see [The server's name](./tls#the-servers-name))
- **Client certificate and the check**: Node finishes the handshake before anybody can judge the server. All parts of a check but a verifier that suspends are asked before Node writes the client's last flight, so a server they refuse does not see the client's certificate (measured on Node 18.20 to 26.15, TLS 1.3). **While a verifier is suspended that flight goes out: a server it refuses afterwards has seen the client's certificate, and so the name in it.** It never sees the private key or a byte of the app's
- **Client certificate**: Offered only over TLS 1.3. A connect with `withClientIdentity` therefore speaks TLS 1.3 only, whatever `certificateCheck` says and whether or not the server asks for the certificate: a server that has no TLS 1.3 refuses it before any certificate is shown, usually with `TlsFault.RefusedByPeer(TlsAlert.ProtocolVersion, ...)`. Without a client certificate a connect speaks TLS 1.2 too
- **Client certificates on a server**: A server with a PKCS#12 identity that asks for client certificates resumes no TLS session, so every client shows its whole chain on every connection. One with a PEM identity resumes them
- **SNI**: Configurable via `servername` option

### Browser

Browser environments only support WebSocket connections. Direct TCP/TLS sockets are not available due to browser security restrictions.

## Known Limitations

### Certificate Validation Caveats

1. **Self-signed and expired certificates** are refused by `CertificateCheck.Required`; `CertificateCheck.PinnedKey` takes one by its key
2. **Hostname mismatch** requires `CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped)`; the chain is still checked

### Platform-Specific Behaviors

- **Node.js**: Some servers with strict cipher requirements may fail with "handshake failure" errors
- **Linux**: BoringSSL error messages may differ from other platforms
- **JVM**: Some large responses may require multiple reads due to buffer sizing

## Testing TLS Connections

The library includes comprehensive TLS tests against public endpoints:

```kotlin
// Test against well-known HTTPS sites
val tlsConfig = TlsConfig.Default
val response =
    connectTcp(Dial("www.google.com", 443), tlsConfig) {
        write { writeText("GET / HTTP/1.1\r\nHost: www.google.com\r\nConnection: close\r\n\r\n") }
            .fold({ read { readString() } }, { Outcome.failed(it) })
    }.orReturn { return Outcome.failed(it) }
check(response.fold({ it.startsWith("HTTP/") }, { false }))

// Test certificate validation with badssl.com: the default config refuses it
val expired = connectTcp(Dial("expired.badssl.com", 443), tlsConfig) { }
check(expired.fold({ false }, { it is Untrusted }))
```

### Tested Endpoints

| Host | Status | Notes |
|------|--------|-------|
| google.com | ✅ Reliable | All platforms |
| cloudflare.com | ✅ Reliable | All platforms |
| httpbin.org | ✅ Reliable | All platforms |
| example.com | ⚠️ Variable | Some Node.js issues |
| nginx.org | ⚠️ Variable | Some Node.js issues |

## Security Recommendations

1. **Always use `connectTcp(dial, TlsConfig.Default)`** in production (certificate validation enabled)
2. **Never disable certificate validation** in production code
3. **Pin certificates** for high-security applications (not yet supported by this library)
4. **Keep dependencies updated** for security patches
5. **Monitor TLS version support** - TLS 1.0/1.1 are deprecated

### Apple server TLS and mutual TLS: limits

- **A PKCS#12 store with an EC key made by LibreSSL can be unusable on Apple platforms.** macOS's own `/usr/bin/openssl` is LibreSSL. It leaves out the
  leading zero bytes of an EC private key, which one key in 256 has, and Apple's import then gives no identity and no error: the bind or connect
  fails with `TlsFault.IdentityNotMade` every time. Make the store with OpenSSL, or give the certificate and key as PEM.
- **PEM identities take an RSA or EC key.** Another algorithm (Ed25519) fails the bind or the connect with `TlsIdentityFault.UnsupportedKeyAlgorithm`. `TlsFault.IdentityNotMade` says that the certificate and key show no fault and the system made no identity of them: try again.
- **`ClientAuth.Optional` is unsupported.** Network.framework has no switch that asks for a certificate without requiring one; the bind fails with `TlsIdentityFault.ClientAuthOptionalUnsupported`. Use `None` or `Required`.
- **Simulator mTLS trust.** The iOS Simulator answers every trust evaluation of a `simctl spawn` process with `errSecInternal` (-26276), so a server there cannot vouch for any client certificate and refuses them all; mutual TLS that must accept a client is verified on macOS and devices.
- **Handshake-failure classification.** Security reports a client that sent no certificate as `errSSLHandshakeFail` (-9858) or `errSSLCertificateRequired` (-9863). With `ClientAuth.Required`, both are classified as `ClientCertificateRejected(NoPeerCertificate)`; a client that failed the handshake for another reason and surfaced -9858 is classified the same way, because the code does not distinguish them.

### Apple TLS close: a reset can lose unread data

On Apple, nothing ends our direction of a TLS connection short of the cancel that carries the close_notify, so a close does not wait for the peer to finish. If the peer is still sending and some of its bytes are still in the kernel when the connection is cancelled, the close can end as a reset, and data the peer has not read yet can be lost. To be sure the peer has everything, read until the peer's end, or have your protocol acknowledge the last message, before closing.
