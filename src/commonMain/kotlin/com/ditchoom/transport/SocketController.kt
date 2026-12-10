package com.ditchoom.transport

import com.ditchoom.buffer.flow.ByteSink

/**
 * A bidirectional socket as a [ByteSink] (write + the injected read/write policies +
 * [close]), plus socket-level addressing. `isOpen`, `write`, `writeGathered`, and `close`
 * come from the byte trichotomy in `buffer-flow`.
 */
interface SocketController : ByteSink {
    suspend fun localPort(): Int

    suspend fun remotePort(): Int
}
