package com.ditchoom.socket

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress

/**
 * Where a server listens that asks for [port] on [host]: on the host it is given. Without one, a named port is on localhost, and a port
 * for the system to pick (null here, which the JDK's bind takes) is on every address.
 *
 * Making the address looks the host up, which blocks, so it is made on [Dispatchers.IO] and never on the caller's thread.
 */
internal suspend fun listenAddress(
    port: Int,
    host: String?,
): InetSocketAddress? =
    when {
        port > 0 -> withContext(Dispatchers.IO) { InetSocketAddress(host ?: "localhost", port) }
        host != null -> withContext(Dispatchers.IO) { InetSocketAddress(host, 0) }
        else -> null
    }
