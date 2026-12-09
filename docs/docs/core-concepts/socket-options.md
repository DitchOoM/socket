---
sidebar_position: 4
title: Socket Options
---

# Transport Configuration

A `TransportConfig` carries everything a connect needs besides the host and port: TLS, timeouts, buffer allocation,
read and write deadlines, name resolution, and the TCP knobs. Start from `TransportConfig.Default`; each `with…`
answers a new value.

```kotlin
// TLS with certificate validation, a 5 s connect bound, Nagle off
val config = TransportConfig.Default.withTls(TlsConfig.Default).withConnectTimeout(5.seconds).withNoDelay()
ClientSocket.connect("example.com", 443, config) { … }

// TLS with all validation disabled (development only)
TransportConfig.Default.withTls(TlsConfig.Insecure)
```

## TCP knobs

The socket-level options live in `IoTuning`, set with `withIo`:

```kotlin
val config =
    TransportConfig.Default.withIo(
        IoTuning(
            tcpNoDelay = true,       // low-latency, disable batching
            keepAlive = true,        // detect dead connections
            receiveBuffer = 65536,   // 64KB receive buffer
            sendBuffer = 65536,      // 64KB send buffer
        ),
    )

val socket = ClientSocket.connect("example.com", 80, config).orReturn { return it }
```

## Option Details

### `tcpNoDelay`

Disables Nagle's algorithm. When `true`, small packets are sent immediately without waiting to batch them. Use for latency-sensitive protocols (e.g., interactive sessions, real-time messaging).

### `reuseAddress`

Allows binding to an address that is in `TIME_WAIT` state. Useful for servers that need to restart quickly.

### `keepAlive`

Enables TCP keep-alive probes. The OS will periodically send probes on idle connections to detect if the remote peer is still reachable.

### `receiveBuffer` / `sendBuffer`

Sets the OS-level socket buffer sizes. Larger buffers can improve throughput for high-bandwidth connections but use more memory.

### `tls`

Configures TLS for the connection. Set to a `TlsConfig` to enable TLS, or leave as `null` (the default) for plaintext. See [TLS/SSL](./tls.md) and [TLS Support Matrix](./tls-support-matrix.md) for details.
