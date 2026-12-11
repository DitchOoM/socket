package com.ditchoom.quic.tuning

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ByteCount

/** Flow control limits for a QUIC connection. */
data class FlowControl(
    /** Maximum data the peer may send across all streams (bytes). */
    val initialMaxData: ByteCount = 10.MiB,
    /** Max data on a locally-initiated bidirectional stream (bytes). */
    val initialMaxStreamDataBidiLocal: ByteCount = 1.MiB,
    /** Max data on a remotely-initiated bidirectional stream (bytes). */
    val initialMaxStreamDataBidiRemote: ByteCount = 1.MiB,
    /** Max data on a unidirectional stream (bytes). */
    val initialMaxStreamDataUni: ByteCount = 1.MiB,
    /**
     * The ceiling the connection-level receive window auto-tunes up to (bytes). The window starts at
     * [initialMaxData] and grows only while the peer keeps it full, so this is memory a connection can
     * commit, not memory it does commit. Credit is extended after half the window is consumed, so a path
     * sustains at most `maxConnectionWindow / 2` per round trip.
     */
    val maxConnectionWindow: ByteCount = DEFAULT_MAX_CONNECTION_WINDOW,
    /**
     * The ceiling a stream's receive window auto-tunes up to (bytes), starting at the stream's initial
     * limit. A single stream sustains at most `maxStreamWindow / 2` per round trip, so the default
     * carries a 2.5 GbE link at 50 ms.
     */
    val maxStreamWindow: ByteCount = DEFAULT_MAX_STREAM_WINDOW,
) {
    init {
        require(initialMaxData >= ByteCount.ZERO) { "initialMaxData must be non-negative" }
        require(initialMaxStreamDataBidiLocal >= ByteCount.ZERO) { "initialMaxStreamDataBidiLocal must be non-negative" }
        require(initialMaxStreamDataBidiRemote >= ByteCount.ZERO) { "initialMaxStreamDataBidiRemote must be non-negative" }
        require(initialMaxStreamDataUni >= ByteCount.ZERO) { "initialMaxStreamDataUni must be non-negative" }
        require(maxConnectionWindow > ByteCount.ZERO) { "maxConnectionWindow must be positive" }
        require(maxStreamWindow > ByteCount.ZERO) { "maxStreamWindow must be positive" }
    }

    companion object {
        /** 128 MiB: twice the stream ceiling, so two streams can run at their full window together. */
        val DEFAULT_MAX_CONNECTION_WINDOW: ByteCount = 128.MiB

        /** 64 MiB: half of it per round trip is 32 MiB, which fills 80 % of a 2.5 GbE link at 50 ms. */
        val DEFAULT_MAX_STREAM_WINDOW: ByteCount = 64.MiB
    }
}
