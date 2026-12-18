package com.ditchoom.quic.tuning

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.MiB

/**
 * Flow control of a QUIC connection's receive side.
 *
 * The windows are autotuned by quiche: each one starts at its `initial*` value and doubles whenever the peer fills it
 * faster than two round trips, so a fast reader on a long path grows it by itself and a slow reader never does.
 * [maxConnectionWindow] and [maxStreamWindow] are the only part left to set, and they are memory caps, not window sizes:
 * nothing is reserved up to them, and they are handed to quiche as its maximum windows, never as initial ones.
 */
data class FlowControl(
    /** The connection window the peer starts with: the data it may send across all streams before the first update (bytes). */
    val initialMaxData: ByteCount = 10.MiB,
    /** The window a locally-initiated bidirectional stream starts with (bytes). */
    val initialMaxStreamDataBidiLocal: ByteCount = 1.MiB,
    /** The window a remotely-initiated bidirectional stream starts with (bytes). */
    val initialMaxStreamDataBidiRemote: ByteCount = 1.MiB,
    /** The window a unidirectional stream starts with (bytes). */
    val initialMaxStreamDataUni: ByteCount = 1.MiB,
    /**
     * Memory cap: the most the connection-level receive window may grow to (bytes). It is quiche's maximum connection
     * window; the window itself starts at [initialMaxData] and grows only while the peer keeps it full, so this is memory
     * a connection can commit, not memory it does commit. Credit is extended after half the window is consumed, so a path
     * sustains at most `maxConnectionWindow / 2` per round trip: a cap set too low limits throughput on a long fast path.
     */
    val maxConnectionWindow: ByteCount = DEFAULT_MAX_CONNECTION_WINDOW,
    /**
     * Memory cap: the most one stream's receive window may grow to (bytes). It is quiche's maximum stream window; each
     * window starts at its `initial*` value. A single stream sustains at most `maxStreamWindow / 2` per round trip, so the
     * default carries a 2.5 GbE link at 50 ms.
     */
    val maxStreamWindow: ByteCount = DEFAULT_MAX_STREAM_WINDOW,
) {
    init {
        require(maxConnectionWindow > ByteCount.ZERO) { "maxConnectionWindow must be positive" }
        require(maxStreamWindow > ByteCount.ZERO) { "maxStreamWindow must be positive" }
    }

    companion object {
        /** 128 MiB: twice the stream cap, so two streams can run at their full window together. */
        val DEFAULT_MAX_CONNECTION_WINDOW: ByteCount = 128.MiB

        /** 64 MiB: half of it per round trip is 32 MiB, which fills 80 % of a 2.5 GbE link at 50 ms. */
        val DEFAULT_MAX_STREAM_WINDOW: ByteCount = 64.MiB
    }
}
