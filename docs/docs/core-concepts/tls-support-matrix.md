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
| Client certificate (mTLS, `TlsConfig.withClientIdentity`) | ✅ | ❌ typed failure | ✅ PKCS#12 only | ❌ typed failure | N/A |
| TLS on a TCP server (`TransportConfig.withServerTls`) | ✅ | ❌ typed failure | ✅ PKCS#12 identity; `ClientAuth.None` / `Required` (not `Optional`) | ❌ typed failure | N/A |

## TLS Configuration

TLS is a setting of the `TransportConfig`, `withTls(TlsConfig)`; the connected socket reports what was negotiated in
`tls` (`Tls.Negotiated(alpn, version, resumption)` or `Tls.None`):

```kotlin
val config = TransportConfig.Default.withTls(TlsConfig.Default)
val negotiated = TcpConnection.connect("example.com", 443, config) {
    tls as Tls.Negotiated
}.orReturn { return Outcome.failed(it) }
```

`resumption` says whether the handshake resumed an earlier session, and from what:

| Platform | What it reports |
|----------|-----------------|
| JVM / Android | `Full`; `Ticket` (TLS 1.3); `Resumed` (TLS 1.2, ticket or session id not told apart); `Unreported` when the session was made in the millisecond the handshake began |
| Linux (OpenSSL) | `Full`, `Ticket` or `SessionId` |
| Node.js | `Full`, `Ticket` or `SessionId` |
| Apple (Network.framework) | `Unreported`: its metadata says nothing of resumption |

### Available Options

| Option | Default | Description |
|--------|---------|-------------|
| `certificateCheck` | `CertificateCheck.Required()` | `Required(hostname)`: the chain must lead to a trusted root and be unexpired, and the name is checked unless `hostname` is `HostnameCheck.Skipped`. `Skipped`: any certificate is accepted (testing only) |
| `applicationProtocols` | none | ALPN protocols offered, most preferred first |
| `clientIdentity` | none | A `TlsIdentity` (PEM or PKCS#12) presented to a server that asks for a certificate. JVM, Android and Apple; elsewhere the connect answers `TlsIdentityUnusable(ClientIdentityUnsupported)`. **Apple takes PKCS#12 only** (owner decision 2026-12-12: a PEM identity would need the private `SecIdentityCreate`, an App Store rejection risk): `TlsIdentity.pem(...)` fails the connect with `TlsIdentityUnusable(PemUnsupportedOnPlatform)`, never silently. The PKCS#12 identity is built in process memory (`SecPKCS12Import` with `kSecImportToMemoryOnly`): no keychain is read or written |

```kotlin
// Chain checked, name not
TlsConfig.Default.withCertificateCheck(CertificateCheck.Required(HostnameCheck.Skipped))
// Nothing checked (a self-signed or expired certificate is accepted)
TlsConfig.Default.withCertificateCheck(CertificateCheck.Skipped)
```

A name check without a certificate check is not expressible: an unverified certificate names whatever its sender chooses.

### Presets

For convenience, presets are available on `TlsConfig`:

```kotlin
// Production: TLS with all validation enabled
val strictOptions = TransportConfig.Default.withTls(TlsConfig.Default)

// Development/Testing: TLS with validation disabled
val devOptions = TransportConfig.Default.withTls(TlsConfig.Insecure)

// TLS on top of other settings
val custom = TransportConfig.Default.withNoDelay().withTls(TlsConfig.Default)
```

**Warning:** Only use `TlsConfig.Insecure` for development and testing. Never use in production.

## Platform Implementation Details

### JVM/Android

- **Implementation**: `SSLEngine` wrapping NIO sockets
- **Trust Store**: Uses system trust store (`cacerts`)
- **Certificate Validation**: Enforced by default via `SSLContext`
- **Hostname Verification**: Automatic via `SSLEngine.setSSLParameters()`

### Linux Native

- **Implementation**: OpenSSL 3.0 (statically linked)
- **Trust Store**: System CA certificates (`/etc/ssl/certs/`, `/etc/pki/tls/certs/`)
- **Certificate Validation**: Configurable via `SSL_CTX_set_verify()`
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

### Node.js

- **Implementation**: Node.js `tls` module
- **Trust Store**: System CA store or bundled Mozilla CA bundle
- **Certificate Validation**: Configurable via `rejectUnauthorized` option; without the name check, a `checkServerIdentity` that accepts any name
- **SNI**: Configurable via `servername` option

### Browser

Browser environments only support WebSocket connections. Direct TCP/TLS sockets are not available due to browser security restrictions.

## Known Limitations

### Certificate Validation Caveats

1. **Self-signed and expired certificates** require `CertificateCheck.Skipped`
2. **Hostname mismatch** requires `CertificateCheck.Required(HostnameCheck.Skipped)`; the chain is still checked

### Platform-Specific Behaviors

- **Node.js**: Some servers with strict cipher requirements may fail with "handshake failure" errors
- **Linux**: OpenSSL error messages may differ from other platforms
- **JVM**: Some large responses may require multiple reads due to buffer sizing

## Testing TLS Connections

The library includes comprehensive TLS tests against public endpoints:

```kotlin
// Test against well-known HTTPS sites
val config = TransportConfig.Default.withTls(TlsConfig.Default)
val response =
    TcpConnection.connect("www.google.com", 443, config) {
        write { writeText("GET / HTTP/1.1\r\nHost: www.google.com\r\nConnection: close\r\n\r\n") }
            .fold({ read { readString() } }, { Outcome.failed(it) })
    }.orReturn { return Outcome.failed(it) }
check(response.fold({ it.startsWith("HTTP/") }, { false }))

// Test certificate validation with badssl.com: the default config refuses it
val expired = TcpConnection.connect("expired.badssl.com", 443, config) { }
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

1. **Always use `TransportConfig.Default.withTls(TlsConfig.Default)`** in production (certificate validation enabled)
2. **Never disable certificate validation** in production code
3. **Pin certificates** for high-security applications (not yet supported by this library)
4. **Keep dependencies updated** for security patches
5. **Monitor TLS version support** - TLS 1.0/1.1 are deprecated

### Apple server TLS and mutual TLS: limits

- **PKCS#12 only.** A PEM `TlsIdentity` fails the bind (server) or the connect (client) with `TlsIdentityFault.PemUnsupportedOnPlatform`; pass `TlsIdentity.pkcs12(...)`.
- **`ClientAuth.Optional` is unsupported.** Network.framework has no switch that asks for a certificate without requiring one; the bind fails with `TlsIdentityFault.ClientAuthOptionalUnsupported`. Use `None` or `Required`.
- **Simulator mTLS trust.** The iOS Simulator answers every trust evaluation of a `simctl spawn` process with `errSecInternal` (-26276), so a server there cannot vouch for any client certificate and refuses them all; mutual TLS that must accept a client is verified on macOS and devices.
- **Handshake-failure classification.** Security reports a client that sent no certificate as `errSSLHandshakeFail` (-9858) or `errSSLCertificateRequired` (-9863). With `ClientAuth.Required`, both are classified as `ClientCertificateRejected(NoPeerCertificate)`; a client that failed the handshake for another reason and surfaced -9858 is classified the same way, because the code does not distinguish them.

### Apple TLS close: a reset can lose unread data

On Apple, nothing ends our direction of a TLS connection short of the cancel that carries the close_notify, so a close does not wait for the peer to finish. If the peer is still sending and some of its bytes are still in the kernel when the connection is cancelled, the close can end as a reset, and data the peer has not read yet can be lost. To be sure the peer has everything, read until the peer's end, or have your protocol acknowledge the last message, before closing.
