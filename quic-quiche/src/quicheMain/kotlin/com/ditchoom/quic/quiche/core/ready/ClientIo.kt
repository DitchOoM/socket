package com.ditchoom.quic.quiche.core.ready

/**
 * How a client's own sockets reach the network, chosen once per process.
 *
 * [Link] is the datagram seam every other protocol uses: the client's sockets are [com.ditchoom.io.datagram.DatagramLink]s of
 * the platform's engine (the JDK's channels on a JVM, epoll on Kotlin/Native Linux). [Direct] is the core's own io for the
 * stack (`qnet`, NIO on Windows, Network.framework on Apple). A server's sockets are never links: they are [Direct].
 */
internal enum class ClientIo { Link, Direct }

/**
 * This process's choice. On a JVM the system property `socket.quic.client.io` (`link` or `direct`) picks it, and `direct` is
 * the default until the release's comparison decides; on Kotlin/Native Linux the environment variable `SOCKET_QUIC_CLIENT_IO` does; Apple's targets run [Direct].
 */
internal expect fun clientIoOfThisProcess(): ClientIo
