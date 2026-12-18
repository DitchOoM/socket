---
sidebar_position: 4
title: Socket Options
---

# Transport Configuration

A `TransportConfig` carries everything a connect needs besides the host and port: TLS, timeouts, buffer allocation,
read and write deadlines, name resolution, and the TCP knobs. Start from `TransportConfig.Default`; each `with…`
answers a new value.

```kotlin 
// TLS with certificate validation and a 5 s connect bound
val config = TransportConfig.Default.withTls(TlsConfig.Default).withConnectTimeout(5.seconds)
TcpConnection.connect("example.com", 443, config) { /* the socket is this */ }

// TLS with all validation disabled (development only)
TransportConfig.Default.withTls(TlsConfig.Insecure)
```

## TCP knobs

The socket-level options live in `IoTuning`, set with `withIo`. Start from `IoTuning.Default` (no option on besides the
always-on TCP_NODELAY, the kernel's buffer sizes, reads of at most 64 KiB):

```kotlin
val config =
    TransportConfig.Default.withIo(
        IoTuning.Default
            .withKeepAlive()             // detect dead connections
            .withReceiveBuffer(64.KiB)   // 64 KiB receive buffer
            .withSendBuffer(64.KiB),     // 64 KiB send buffer
    )

TcpConnection.connect("example.com", 80, config) { /* the socket is this */ }.orReturn { return Outcome.failed(it) }
```

## Option Details

### TCP_NODELAY (always on, no setting)

Nagle's algorithm is off on every connection, dialled or accepted, on every platform: small writes leave at once, so
request/response protocols never wait for a delayed ACK. There is no option to turn it off. The library batches in user
space instead, before the kernel: writes queued together leave in one send per loop pass, and `writeGathered` /
`writeGroup` send several buffers as one. An application that writes a header and a body as two awaited writes in two
separate passes sends two segments; send them with `writeGathered` to make them one.

### `withReuseAddress()` (`TcpOption.ReuseAddress`)

Allows binding to an address that is in `TIME_WAIT` state. Useful for servers that need to restart quickly.

### `withKeepAlive()` (`TcpOption.KeepAlive`)

Enables TCP keep-alive probes. The OS will periodically send probes on idle connections to detect if the remote peer is still reachable.

### `withReceiveBuffer(bytes)` / `withSendBuffer(bytes)`

Sets the OS-level socket buffer sizes (`KernelBuffer.Bytes`); left alone they are `KernelBuffer.System`. Larger buffers can improve throughput for high-bandwidth connections but use more memory.

### `withReadBufferSize(bytes)`

The most one read takes, 64 KiB by default.

### `tls`

Configures TLS for the connection. Set to a `TlsConfig` to enable TLS, or leave as `null` (the default) for plaintext. See [TLS/SSL](./tls.md) and [TLS Support Matrix](./tls-support-matrix.md) for details.
