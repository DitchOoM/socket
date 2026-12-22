package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.flow.Flow

/**
 * What a platform's TCP server socket does: the library's own seam under `TcpListener` (the one an app binds with `bindTcp`).
 * Each platform and each simulated network implements it; nothing outside this library should.
 */
@InternalSocketApi
interface PlatformTcpListener {
    suspend fun bind(
        at: BindTo,
        backlog: Backlog = Backlog.OsDefault,
    ): Flow<TcpConnection>

    fun isListening(): Boolean

    /**
     * The port actually bound: never 0, whatever the bind asked.
     *
     * @throws TcpException ([TcpFailure.ListenerNotBound]) before [bind] returned.
     */
    fun port(): Port

    suspend fun close()

    companion object
}

/**
 * The queue a listener asks its system for. Without a number it is the largest there is, which the system cuts to its own (Linux somaxconn, macOS
 * 128, Windows 200): past the queue macOS resets a client and Windows refuses it, so a short one costs a burst of clients their connections.
 */
@InternalSocketApi
fun Backlog.asked(): Int =
    when (this) {
        Backlog.OsDefault -> LARGEST_BACKLOG
        is Backlog.AtMost -> connections
    }

private const val LARGEST_BACKLOG = 65535
