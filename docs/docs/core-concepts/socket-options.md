---
sidebar_position: 4
title: Socket Options
---

# Transport Configuration

A `TransportConfig` carries what every transport shares: timeouts, buffer allocation, read and write deadlines and name
resolution. TLS and the TCP knobs are arguments of `connectTcp` and `bindTcp`: `tls` and `options`. Start from
`TransportConfig.Default`; each `with…` answers a new value.

```kotlin 
// TLS with certificate validation and a 5 s connect bound
val config = TransportConfig.Default.withConnectTimeout(5.seconds)
connectTcp(Dial("example.com", 443), TlsConfig.Default, config = config) { /* the socket is this */ }

// TLS with all validation disabled (development only)
import com.ditchoom.transport.tls.InsecureTlsApi

@OptIn(InsecureTlsApi::class)
connectTcp(Dial("localhost", 8443), TlsConfig.Insecure) { }
```

## TCP knobs

The socket-level options are `TcpOptions`, the `options` argument of `connectTcp` and `bindTcp`. Start from
`TcpOptions.Default` (no option on, the kernel's buffer sizes). The read size is `IoTuning.readBufferSize`, set with
`TransportConfig.withIo` (reads of at most 64 KiB):

```kotlin
val options =
    TcpOptions.Default
        .withKeepAlive()             // detect dead connections
        .withReceiveBuffer(64.KiB)   // 64 KiB receive buffer
        .withSendBuffer(64.KiB)      // 64 KiB send buffer

connectTcp(Dial("example.com", 443), TlsConfig.Default, options = options) { /* the socket is this */ }.orReturn { return Outcome.failed(it) }
```

## Option Details

### No-delay is always on

Every TCP socket, dialled or accepted, has TCP_NODELAY on, and there is no setting to turn it off. Each awaited write goes out at once, so a request made of two small writes does not wait for the first one's ACK (44 ms on Linux). The cost is a flood of tiny awaited raw writes, which sends more segments than Nagle would; send many small messages with [`queue(value, codec)`](./sending), or build them into one buffer and write that. Do not gather them into one write over TLS on the JVM, Android and native Linux: each buffer of a gathered write is sealed as a record of its own.

### `withReuseAddress()` (`TcpOption.ReuseAddress`)

Allows binding to an address that is in `TIME_WAIT` state. Useful for servers that need to restart quickly.

### `withKeepAlive()` (`TcpOption.KeepAlive`)

Enables TCP keep-alive probes. The OS will periodically send probes on idle connections to detect if the remote peer is still reachable.

### `withReceiveBuffer(bytes)` / `withSendBuffer(bytes)`

Sets the OS-level socket buffer sizes (`KernelBuffer.Bytes`); left alone they are `KernelBuffer.System`. Larger buffers can improve throughput for high-bandwidth connections but use more memory.

## The size of a read

`IoTuning.withReadBufferSize(bytes)`, given to `TransportConfig.withIo`, is the most one read takes, 64 KiB by default. It is not a TCP option: it is the same
for every transport.

## `tls`

`connectTcp(to, TlsConfig.Default)` speaks TLS. The second argument has no default: clear text is `connectTcp(to, ClientTls.Plaintext)`, written out, so that a forgotten argument never sends a password readable. See [TLS/SSL](./tls.md) and [TLS Support Matrix](./tls-support-matrix.md) for details.
