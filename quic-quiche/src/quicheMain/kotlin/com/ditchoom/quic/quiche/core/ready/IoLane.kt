package com.ditchoom.quic.quiche.core.ready

/**
 * How a socket of this process reaches the network, chosen once per process and separately for clients and for servers.
 *
 * [Link] is the datagram seam every other protocol uses: the sockets are [com.ditchoom.io.datagram.DatagramLink]s of the
 * platform's engine (the JDK's channels on a JVM, epoll on Kotlin/Native Linux, Network.framework connections and POSIX sockets on Apple), reached through the core's one adapter, `LinkBatchIo`.
 * [Direct] is the core's own io for the stack (`qnet`, NIO on Windows, Network.framework on Apple). A server on a link is one any-peer
 * socket: it has no siblings, and no second socket (only a client moves).
 */
internal enum class IoLane { Link, Direct }

/**
 * This process's choice for a client's sockets. On a JVM the system property `socket.quic.client.io` (`link` or `direct`) picks it, and
 * `direct` is the default until the release's comparison decides; on Kotlin/Native the environment variable
 * `SOCKET_QUIC_CLIENT_IO` does, as it does on Apple's targets.
 */
internal expect fun clientIoOfThisProcess(): IoLane

/**
 * This process's choice for a server's socket, the same shape: the system property `socket.quic.server.io` on a JVM, the environment
 * variable `SOCKET_QUIC_SERVER_IO` on Kotlin/Native (Linux and Apple). The default is [IoLane.Direct].
 */
internal expect fun serverIoOfThisProcess(): IoLane
