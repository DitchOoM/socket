package com.ditchoom.io.loop

import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.concurrent.atomics.incrementAndFetch
import com.ditchoom.io.InternalIoApi

/**
 * [size] loops, each one owned platform thread, handed out round-robin and started on first use. A loop that stopped is
 * replaced the next time its place comes round. Threads are daemons, so a loop never keeps a process alive.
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

    /** How many loops the group spreads over. */
    val size: Int get() = loops.size

    fun next(): ChannelLoop {
        // Masked, not floorMod: Math.floorMod(int, int) arrived in Android API 24.
        val index = (next.fetchAndIncrement() and Int.MAX_VALUE) % loops.size
        while (true) {
            val seen = loops.loadAt(index)
            if (seen is Slot2.Started && seen.loop.isRunning) return seen.loop
            val fresh = make("$prefix-${made.incrementAndFetch()}")
            if (loops.compareAndSetAt(index, seen, Slot2.Started(fresh))) {
                fresh.start()
                return fresh
            }
            // Another caller filled the slot first: this loop never starts, and its selector must not outlive it.
            fresh.discard()
        }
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
