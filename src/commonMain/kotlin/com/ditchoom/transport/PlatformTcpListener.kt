package com.ditchoom.transport

import kotlinx.coroutines.flow.Flow

/**
 * What a platform's TCP server socket does: the library's own seam under `TcpListener` (the one an app binds with `bindTcp`).
 * Each platform and each simulated network implements it; nothing outside this library should.
 */
@InternalSocketApi
interface PlatformTcpListener {
    suspend fun bind(
        port: Int = -1,
        host: String? = null,
        backlog: Int = 0,
    ): Flow<TcpConnection>

    fun isListening(): Boolean

    fun port(): Int

    suspend fun close()

    companion object
}
