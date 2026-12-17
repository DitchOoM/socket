package com.ditchoom.transport

import kotlinx.coroutines.flow.Flow

interface TcpListener {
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
