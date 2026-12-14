package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.transport.TransportConfig

/**
 * Whether [factory] is the process's network factory, which the entry points give every connection. The core
 * compares it with this and makes no factory of its own: its buffers come from the factory the caller injected.
 */
internal fun isProcessNetworkFactory(factory: BufferFactory): Boolean = factory === TransportConfig.Default.bufferFactory
