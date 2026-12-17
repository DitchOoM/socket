package com.ditchoom.quic.quiche.core.ready

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

/**
 * `SOCKET_QUIC_CLIENT_IO=link` runs a client's sockets as links of the epoll engine; anything else is [ClientIo.Direct], until
 * the release's comparison decides.
 */
@OptIn(ExperimentalForeignApi::class)
private val chosen: ClientIo =
    when (getenv("SOCKET_QUIC_CLIENT_IO")?.toKString()) {
        "link" -> ClientIo.Link
        else -> ClientIo.Direct
    }

internal actual fun clientIoOfThisProcess(): ClientIo = chosen
