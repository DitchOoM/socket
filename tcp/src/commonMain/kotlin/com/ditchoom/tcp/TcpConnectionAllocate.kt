package com.ditchoom.tcp


/**
 * Allocates the platform client socket, injecting [config] **at allocation time** so the concrete
 * implementation can be chosen from it (e.g. JVM I/O strategy; datagram-vs-stream for UDP) and so the
 * connection's [com.ditchoom.io.Deadline] / [com.ditchoom.io.Deadline] are real
 * immutable vals rather than reassigned at [TcpClientConnection.open]. Config is injected once, here;
 * [TcpClientConnection.open] does not take it.
 */
internal expect fun TcpConnection.Companion.allocate(config: TcpConfig = TcpConfig.Default): TcpClientConnection

/** [allocate] for a plain (no TLS, default options) client over [config]. */
internal fun TcpConnection.Companion.allocate(config: com.ditchoom.transport.TransportConfig): TcpClientConnection =
    allocate(TcpConfig.client(config))
