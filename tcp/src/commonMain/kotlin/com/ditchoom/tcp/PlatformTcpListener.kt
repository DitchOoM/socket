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
     * @throws ListenerNotBound before [bind] returned.
     */
    fun port(): Port

    suspend fun close()

    companion object
}

/** [PlatformTcpListener.port] was asked of a listener no [PlatformTcpListener.bind] has completed on. */
@InternalSocketApi
class ListenerNotBound : IllegalStateException("the listener is not bound")
