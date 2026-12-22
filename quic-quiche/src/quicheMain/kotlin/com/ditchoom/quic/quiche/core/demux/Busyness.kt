package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.quic.quiche.core.observe.ServerCounts

/**
 * How loaded the server is with handshakes, read from the load it is given: calm below a quarter of the handshake bound,
 * busy from a quarter of it, calm again only below an eighth (so the state does not flap around one number). The server
 * tells each change once. Loop thread only.
 */
@LoopOnly
internal class Busyness(
    bound: Int,
    private val counts: ServerCounts,
) {
    sealed interface Level {
        data object Calm : Level

        data object Busy : Level
    }

    private val begins = maxOf(1, bound / BEGIN_DIVISOR)
    private val ends = maxOf(1, bound / END_DIVISOR)
    private var level: Level = Level.Calm

    /** The level as of the last [read]. */
    fun level(): Level = level

    /** The level with [load] unfinished or held handshakes, telling a change. */
    fun read(load: Long): Level {
        when (level) {
            is Level.Calm -> if (load >= begins) level = Level.Busy.also { counts.busyBegan(load) }
            is Level.Busy -> if (load < ends) level = Level.Calm.also { counts.busyEnded(load) }
        }
        return level
    }

    companion object {
        /** Busy begins at this fraction of the bound: 1/4. */
        const val BEGIN_DIVISOR = 4

        /** Busy ends below this fraction: 1/8. */
        const val END_DIVISOR = 8
    }
}
