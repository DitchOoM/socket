package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * [size] loops, each one owned platform thread, handed out round-robin and started on first use. A loop that stopped is
 * replaced the next time its place comes round. Threads are daemons, so a loop never keeps a process alive.
 *
 * A loop takes descriptors and a thread of the system, which may have none left. A place whose loop cannot be made then is
 * tried again the next time it comes round, and its caller gets another place's loop: only a group with no loop at all refuses.
 */
@InternalIoApi
class ChannelLoopGroup internal constructor(
    size: Int,
    private val prefix: String,
    private val make: (String) -> ChannelLoop,
) {
    constructor(size: Int, prefix: String) : this(size, prefix, { ChannelLoop(it) })

    private val loops = AtomicArray<Slot2>(size.coerceIn(1, MAX_LOOPS)) { Slot2.Empty }
    private val next = AtomicInt(0)
    private val made = AtomicInt(0)
    private val elsewhere = AtomicInt(0)

    /** How many loops the group spreads over. */
    val size: Int get() = loops.size

    /** The next loop, running; [refused] is told why the system gives none, and holds what its caller must let go of first. */
    fun next(refused: (Throwable) -> Nothing): ChannelLoop {
        // Masked, not floorMod: Math.floorMod(int, int) arrived in Android API 24.
        val index = (next.fetchAndIncrement() and Int.MAX_VALUE) % loops.size
        while (true) {
            val seen = loops.loadAt(index)
            if (seen is Slot2.Started && seen.loop.isRunning) return seen.loop
            val fresh =
                try {
                    make("$prefix-${made.incrementAndFetch()}")
                } catch (none: Throwable) {
                    return anotherOr(none, refused)
                }
            if (loops.compareAndSetAt(index, seen, Slot2.Started(fresh))) {
                return when (val started = fresh.start()) {
                    ChannelLoop.Start.Started -> fresh
                    is ChannelLoop.Start.NoThread -> anotherOr(started.why, refused)
                }
            }
            // Another caller filled the slot first: this loop never starts, and its selector must not outlive it.
            fresh.discard()
        }
    }

    /** The loops there are, in turn: a connection keeps its loop for life, so those opened in a shortage must not all be given one. */
    private fun anotherOr(
        why: Throwable,
        refused: (Throwable) -> Nothing,
    ): ChannelLoop {
        val turn = elsewhere.fetchAndIncrement() and Int.MAX_VALUE
        while (true) {
            val there = (0 until loops.size).count { runningAt(it) is Slot2.Started }
            if (there == 0) refused(why)
            var before = turn % there
            for (i in 0 until loops.size) {
                val seen = runningAt(i)
                if (seen is Slot2.Started && before-- == 0) return seen.loop
            }
            // One stopped since they were counted.
        }
    }

    /** The place's loop while it runs, else [Slot2.Empty]. */
    private fun runningAt(index: Int): Slot2 {
        val seen = loops.loadAt(index)
        return if (seen is Slot2.Started && seen.loop.isRunning) seen else Slot2.Empty
    }

    private sealed interface Slot2 {
        data object Empty : Slot2

        class Started(
            val loop: ChannelLoop,
        ) : Slot2
    }

    companion object {
        /** The loops every TCP and UDP channel of this process is seated on: one set of threads for both. */
        val shared: ChannelLoopGroup by lazy { ChannelLoopGroup(defaultSize(), "io-loop") }

        private const val MAX_LOOPS = 16
        private const val DEFAULT_MAX_LOOPS = 4

        /** `availableProcessors / 2` loops, between 1 and 4; `-Dsocket.loop.threads=N` overrides it (1..16). */
        fun defaultSize(): Int {
            val byCores = (hostProcessors() / 2).coerceIn(1, DEFAULT_MAX_LOOPS)
            return when (val set = hostSetting("socket.loop.threads")) {
                is HostSetting.Set -> set.value.toIntOrNull() ?: byCores
                HostSetting.Unset -> byCores
            }
        }
    }
}
