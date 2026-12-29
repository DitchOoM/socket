@file:Suppress("unused") // Loaded at runtime via multi-release JAR

package com.ditchoom.quic.quiche

import java.lang.foreign.Arena
import java.lang.foreign.ValueLayout.JAVA_BOOLEAN
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG

/**
 * The initialised binding: whoever has one knows that no call builds a handle any more. Linking a downcall takes the JDK
 * milliseconds and building a layout's accessor takes its process-wide cache, so a loop that made the first call would keep its
 * connections waiting, and a second loop would wait for the first.
 */
internal class FfmBinding private constructor(
    private val library: FfmLibrary,
    private val accessors: FfmAccessors,
    private val hot: HotCalls,
    private val conn: ConnCalls,
    private val config: ConfigCalls,
    private val server: ServerCalls,
    private val path: PathCalls,
    private val multipath: MultipathCalls,
    private val simulation: SimulationCalls,
    private val libc: LibcCalls,
) {
    companion object {
        /** Opens the library and builds every handle. Blocks: only a loader calls it. */
        fun link(): FfmBinding =
            FfmBinding(
                FfmLibrary,
                FfmAccessors,
                HotCalls,
                ConnCalls,
                ConfigCalls,
                ServerCalls,
                PathCalls,
                MultipathCalls,
                SimulationCalls,
                LibcCalls,
            )
    }
}

/**
 * The accessors behind `MemorySegment.get` and `set` for every layout [FfmQuicheApi] reads or writes. The JDK builds one at the
 * first access through a layout and keeps it in the layout, itself a constant, so later accesses are inlined. A `VarHandle` constant
 * of our own cannot replace it: `ValueLayout.varHandle()` takes other coordinates on JDK 21 than on 22 and newer, and this tier runs
 * on both.
 */
internal object FfmAccessors {
    init {
        Arena.ofConfined().use { arena ->
            val room = arena.allocate(JAVA_LONG)
            room.set(JAVA_BOOLEAN, 0L, room.get(JAVA_BOOLEAN, 0L))
            room.set(JAVA_BYTE, 0L, room.get(JAVA_BYTE, 0L))
            room.set(JAVA_INT, 0L, room.get(JAVA_INT, 0L))
            room.set(JAVA_LONG, 0L, room.get(JAVA_LONG, 0L))
        }
    }
}
