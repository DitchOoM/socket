@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.core.demux.LineRoom
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What the connections that ended while they waited for an accept hold together: the one that reaches [room] is the last that is let in. */
@Published
internal class EndedBytes(
    private val room: ByteCount,
) {
    private val held = AtomicLong(0L)

    fun value(): Long = held.load()

    /** Takes in [bytes], unless as much as [room] is held already. */
    fun takes(bytes: Long): LineRoom {
        while (true) {
            val now = held.load()
            if (now >= room.inWholeBytes) return LineRoom.Full
            if (held.compareAndSet(now, now + bytes)) return LineRoom.Free
        }
    }

    fun gives(bytes: Long) {
        held.fetchAndAdd(-bytes).let { }
    }
}
