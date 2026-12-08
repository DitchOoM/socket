package com.ditchoom.socket.quic.tuning

/** Flow control limits for a QUIC connection. */
data class FlowControl(
    /** Maximum data the peer may send across all streams (bytes). */
    val initialMaxData: Long = 10_485_760,
    /** Max data on a locally-initiated bidirectional stream (bytes). */
    val initialMaxStreamDataBidiLocal: Long = 1_048_576,
    /** Max data on a remotely-initiated bidirectional stream (bytes). */
    val initialMaxStreamDataBidiRemote: Long = 1_048_576,
    /** Max data on a unidirectional stream (bytes). */
    val initialMaxStreamDataUni: Long = 1_048_576,
    /**
     * The ceiling the connection-level receive window auto-tunes up to (bytes). The window starts at
     * [initialMaxData] and grows only while the peer keeps it full, so this is memory a connection can
     * commit, not memory it does commit. Credit is extended after half the window is consumed, so a path
     * sustains at most `maxConnectionWindow / 2` per round trip.
     */
    val maxConnectionWindow: Long = DEFAULT_MAX_CONNECTION_WINDOW,
    /**
     * The ceiling a stream's receive window auto-tunes up to (bytes), starting at the stream's initial
     * limit. A single stream sustains at most `maxStreamWindow / 2` per round trip, so the default
     * carries a 2.5 GbE link at 50 ms.
     */
    val maxStreamWindow: Long = DEFAULT_MAX_STREAM_WINDOW,
) {
    init {
        require(initialMaxData >= 0) { "initialMaxData must be non-negative" }
        require(initialMaxStreamDataBidiLocal >= 0) { "initialMaxStreamDataBidiLocal must be non-negative" }
        require(initialMaxStreamDataBidiRemote >= 0) { "initialMaxStreamDataBidiRemote must be non-negative" }
        require(initialMaxStreamDataUni >= 0) { "initialMaxStreamDataUni must be non-negative" }
        require(maxConnectionWindow > 0) { "maxConnectionWindow must be positive" }
        require(maxStreamWindow > 0) { "maxStreamWindow must be positive" }
    }

    companion object {
        /** 128 MiB: twice the stream ceiling, so two streams can run at their full window together. */
        const val DEFAULT_MAX_CONNECTION_WINDOW: Long = 128L * 1024 * 1024

        /** 64 MiB: half of it per round trip is 32 MiB, which fills 80 % of a 2.5 GbE link at 50 ms. */
        const val DEFAULT_MAX_STREAM_WINDOW: Long = 64L * 1024 * 1024
    }
}
