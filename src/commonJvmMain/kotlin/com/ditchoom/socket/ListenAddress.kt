package com.ditchoom.socket

import java.net.InetSocketAddress

/**
 * Where a server listens that asks for [port] on [host]: on the host it is given. Without one, a named port is on localhost, and a port
 * for the system to pick (null here, which the JDK's bind takes) is on every address.
 */
internal fun listenAddress(
    port: Int,
    host: String?,
): InetSocketAddress? =
    when {
        port > 0 -> InetSocketAddress(host ?: "localhost", port)
        host != null -> InetSocketAddress(host, 0)
        else -> null
    }
