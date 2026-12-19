package com.ditchoom.quic.quiche.core.ready

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

/**
 * `SOCKET_QUIC_CLIENT_IO=link` runs a client's sockets as links of the platform's engine (epoll on Linux; Network.framework and POSIX
 * sockets on Apple), `SOCKET_QUIC_SERVER_IO=link` a server's; anything else is [IoLane.Direct], until the release's comparison decides.
 * The test lanes set both with `-PquicheIo=link`.
 */
@OptIn(ExperimentalForeignApi::class)
private fun laneOf(variable: String): IoLane =
    when (getenv(variable)?.toKString()) {
        "link" -> IoLane.Link
        else -> IoLane.Direct
    }

private val client: IoLane = laneOf("SOCKET_QUIC_CLIENT_IO")

private val server: IoLane = laneOf("SOCKET_QUIC_SERVER_IO")

internal actual fun clientIoOfThisProcess(): IoLane = client

internal actual fun serverIoOfThisProcess(): IoLane = server
