package com.ditchoom.http.client

import com.ditchoom.buffer.ByteCount
import kotlin.concurrent.atomics.AtomicLong

/**
 * How much the contents of one client may be unpacked ahead of the blocks that read them, all together: [TOTAL], and [LEAST] more for each.
 * Before each step a content takes room for the most that step can become, so no server passes the bound, whatever it sent before; what the
 * step did not need goes back at once, so a content that hardly shrank takes hardly any. Each takes a part of what is free: the more blocks
 * hold unread bytes, the smaller the steps. [LEAST] is always given and not counted, so a block never waits for another to read.
 */
internal class UnpackedRoom(
    heldBytes: ByteCount,
) {
    private val free = AtomicLong(TOTAL)
    private val mostEach = heldBytes.inWholeBytes

    /** Room for one step in bytes, all of it to be [giveBack]en; 0 when only [LEAST] is left for it. */
    fun take(): Int {
        while (true) {
            val now = free.load()
            val part = minOf(now / PART, mostEach)
            if (part <= LEAST) return 0
            if (free.compareAndSet(now, now - part)) return part.toInt()
        }
    }

    /** How much of [TOTAL] nobody has. */
    fun left(): Long = free.load()

    fun giveBack(bytes: Int) {
        if (bytes > 0) free.addAndFetch(bytes.toLong()).let { }
    }

    companion object {
        /** With the packed bytes' own bound far away, a hundred blocks stay below the 16 MiB an HTTP/2 connection may hold. */
        const val TOTAL = 8L * 1024 * 1024

        /** What a content may always have unpacked. */
        const val LEAST = 32 * 1024

        /** One content takes an eighth of what is free: 1 MiB when nobody else holds any. */
        private const val PART = 8

        /** The most packed bytes whose unpacked ones fit in [room], in whole chunks, the last of them begun. */
        fun sliceFor(room: Int): Int = (room - Inflater.CHUNK_BYTES) / Inflater.MOST_FROM_ONE - 1
    }
}
