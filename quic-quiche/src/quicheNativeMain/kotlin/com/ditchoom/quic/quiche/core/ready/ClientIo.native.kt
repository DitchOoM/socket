package com.ditchoom.quic.quiche.core.ready

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

/**
 * A client's sockets are links of the platform's engine (epoll on Linux; Network.framework and POSIX sockets on Apple) unless
 * `SOCKET_QUIC_CLIENT_IO=direct` says otherwise, and a server's unless `SOCKET_QUIC_SERVER_IO=direct` does. `direct` is the core's own
 * io, kept selectable only until it is deleted. The test lanes set both with `-PquicheIo=direct|link`.
 */
@OptIn(ExperimentalForeignApi::class)
private fun laneOf(variable: String): IoLane =
    when (getenv(variable)?.toKString()) {
        "direct" -> IoLane.Direct
        else -> IoLane.Link
    }

private val client: IoLane = laneOf("SOCKET_QUIC_CLIENT_IO")

private val server: IoLane = laneOf("SOCKET_QUIC_SERVER_IO")

internal actual fun clientIoOfThisProcess(): IoLane = client

internal actual fun serverIoOfThisProcess(): IoLane = server
