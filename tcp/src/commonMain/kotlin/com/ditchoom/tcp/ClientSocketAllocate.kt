package com.ditchoom.tcp

import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.ClientToServerSocket
import com.ditchoom.transport.TransportConfig

/**
 * Allocates the platform client socket, injecting [config] **at allocation time** so the concrete
 * implementation can be chosen from it (e.g. JVM I/O strategy; datagram-vs-stream for UDP) and so the
 * connection's [com.ditchoom.transport.Deadline] / [com.ditchoom.transport.Deadline] are real
 * immutable vals rather than reassigned at [ClientToServerSocket.open]. Config is injected once, here;
 * [ClientToServerSocket.open] does not take it.
 */
expect fun ClientSocket.Companion.allocate(config: TransportConfig = TransportConfig.Default): ClientToServerSocket
