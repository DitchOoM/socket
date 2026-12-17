@file:OptIn(InternalIoApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.PoolBackedMemory
import com.ditchoom.transport.BufferSeat
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig

/**
 * Whether [factory] is the process's network factory, which the entry points give every connection, or hands out the runs of
 * the process's pool itself (a [PoolBackedMemory] over it, as a test's counting wrapper does): either way its buffers are the
 * process's, and pass between connections through the idle read bank. The core compares it with this and makes no factory of
 * its own: its buffers come from the factory the caller injected. A connection that observes its buffers sits behind a
 * [BufferSeat] over its factory: observing does not change the path, so a seat counts as what it is over. The default factory
 * answers on the first comparison, so the hot path pays nothing for the rest.
 */
internal fun isProcessNetworkFactory(factory: BufferFactory): Boolean {
    val process = TransportConfig.Default.bufferFactory
    return when {
        factory === process -> true
        factory is BufferSeat -> isProcessNetworkFactory(factory.over)
        factory is PoolBackedMemory -> factory.pool === process
        else -> false
    }
}
