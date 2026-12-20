package com.ditchoom.quic.tuning

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.MiB
import com.ditchoom.outcome.Value

/**
 * Flow control limits for a QUIC connection: [Default], changed by the `with` functions, each answering a new value. The constructor
 * is private, so a limit added later never changes a compiled caller.
 */
@Value
class FlowControl private constructor(
    /** Maximum data the peer may send across all streams (bytes). */
    val initialMaxData: ByteCount,
    /** Max data on a locally-initiated bidirectional stream (bytes). */
    val initialMaxStreamDataBidiLocal: ByteCount,
    /** Max data on a remotely-initiated bidirectional stream (bytes). */
    val initialMaxStreamDataBidiRemote: ByteCount,
    /** Max data on a unidirectional stream (bytes). */
    val initialMaxStreamDataUni: ByteCount,
    /**
     * The ceiling the connection-level receive window auto-tunes up to (bytes). The window starts at
     * [initialMaxData] and grows only while the peer keeps it full, so this is memory a connection can
     * commit, not memory it does commit. Credit is extended after half the window is consumed, so a path
     * sustains at most `maxConnectionWindow / 2` per round trip.
     */
    val maxConnectionWindow: ByteCount,
    /**
     * The ceiling a stream's receive window auto-tunes up to (bytes), starting at the stream's initial
     * limit. A single stream sustains at most `maxStreamWindow / 2` per round trip, so the default
     * carries a 2.5 GbE link at 50 ms.
     */
    val maxStreamWindow: ByteCount,
) {
    init {
        require(maxConnectionWindow > ByteCount.ZERO) { "maxConnectionWindow must be positive" }
        require(maxStreamWindow > ByteCount.ZERO) { "maxStreamWindow must be positive" }
    }

    /** These limits with [initialMaxData] set to [value]. */
    fun withInitialMaxData(value: ByteCount): FlowControl =
        FlowControl(
            value,
            initialMaxStreamDataBidiLocal,
            initialMaxStreamDataBidiRemote,
            initialMaxStreamDataUni,
            maxConnectionWindow,
            maxStreamWindow,
        )

    /** These limits with [initialMaxStreamDataBidiLocal] set to [value]. */
    fun withInitialMaxStreamDataBidiLocal(value: ByteCount): FlowControl =
        FlowControl(initialMaxData, value, initialMaxStreamDataBidiRemote, initialMaxStreamDataUni, maxConnectionWindow, maxStreamWindow)

    /** These limits with [initialMaxStreamDataBidiRemote] set to [value]. */
    fun withInitialMaxStreamDataBidiRemote(value: ByteCount): FlowControl =
        FlowControl(initialMaxData, initialMaxStreamDataBidiLocal, value, initialMaxStreamDataUni, maxConnectionWindow, maxStreamWindow)

    /** These limits with [initialMaxStreamDataUni] set to [value]. */
    fun withInitialMaxStreamDataUni(value: ByteCount): FlowControl =
        FlowControl(
            initialMaxData,
            initialMaxStreamDataBidiLocal,
            initialMaxStreamDataBidiRemote,
            value,
            maxConnectionWindow,
            maxStreamWindow,
        )

    /** These limits with [maxConnectionWindow] set to [value]. */
    fun withMaxConnectionWindow(value: ByteCount): FlowControl =
        FlowControl(
            initialMaxData,
            initialMaxStreamDataBidiLocal,
            initialMaxStreamDataBidiRemote,
            initialMaxStreamDataUni,
            value,
            maxStreamWindow,
        )

    /** These limits with [maxStreamWindow] set to [value]. */
    fun withMaxStreamWindow(value: ByteCount): FlowControl =
        FlowControl(
            initialMaxData,
            initialMaxStreamDataBidiLocal,
            initialMaxStreamDataBidiRemote,
            initialMaxStreamDataUni,
            maxConnectionWindow,
            value,
        )

    companion object {
        /** 128 MiB: twice the stream ceiling, so two streams can run at their full window together. */
        val DEFAULT_MAX_CONNECTION_WINDOW: ByteCount = 128.MiB

        /** 64 MiB: half of it per round trip is 32 MiB, which fills 80 % of a 2.5 GbE link at 50 ms. */
        val DEFAULT_MAX_STREAM_WINDOW: ByteCount = 64.MiB

        /** 10 MiB connection, 1 MiB per stream, auto-tuned up to [DEFAULT_MAX_CONNECTION_WINDOW] and [DEFAULT_MAX_STREAM_WINDOW]. */
        val Default: FlowControl =
            FlowControl(10.MiB, 1.MiB, 1.MiB, 1.MiB, DEFAULT_MAX_CONNECTION_WINDOW, DEFAULT_MAX_STREAM_WINDOW)
    }
}
