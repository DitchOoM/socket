package com.ditchoom.quic.quiche.core.ready

/**
 * A client's sockets are links of a datagram engine unless `socket.quic.client.io=direct` says otherwise: qnet's where the process has
 * natives (macOS, Linux, Android: the loop's own poller watches the descriptor, no JDK selector), the JDK engine's channels on the JDK's
 * selector on Windows or without natives. `direct` is the core's own io, kept selectable only until it is deleted.
 *
 * `socket.quic.server.io=direct` does the same for a server's listening socket, which is one any-peer link by default.
 */
private val client: IoLane = laneOf("socket.quic.client.io")

private val server: IoLane = laneOf("socket.quic.server.io")

private fun laneOf(property: String): IoLane =
    when (System.getProperty(property)) {
        "direct" -> IoLane.Direct
        else -> IoLane.Link
    }

internal actual fun clientIoOfThisProcess(): IoLane = client

internal actual fun serverIoOfThisProcess(): IoLane = server
