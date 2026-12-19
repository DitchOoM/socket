package com.ditchoom.quic.quiche.core.ready

/**
 * `socket.quic.client.io=link` runs the client's sockets as links of a datagram engine: qnet's where the process has natives (macOS,
 * Linux, Android: the loop's own poller watches the descriptor, no JDK selector), the JDK engine's channels on the JDK's selector on
 * Windows or without natives. Anything else is [IoLane.Direct]. Direct stays the default until the release's comparison decides: on
 * macOS loopback the link lane's bulk transfer slowed to 22 and 27 MiB/s in two of seven runs where Direct held 1.0 to 1.2 GiB/s.
 *
 * `socket.quic.server.io=link` does the same for a server's listening socket, which is one any-peer link.
 */
private val client: IoLane = laneOf("socket.quic.client.io")

private val server: IoLane = laneOf("socket.quic.server.io")

private fun laneOf(property: String): IoLane =
    when (System.getProperty(property)) {
        "link" -> IoLane.Link
        else -> IoLane.Direct
    }

internal actual fun clientIoOfThisProcess(): IoLane = client

internal actual fun serverIoOfThisProcess(): IoLane = server
