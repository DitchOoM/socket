package com.ditchoom.leakkit

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.testkit.Capture
import com.ditchoom.buffer.testkit.TrackingBufferFactory
import com.ditchoom.buffer.testkit.tracked
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Payloads a test takes from the shared I/O pool ([BufferPool.io]) to hand to a write, counted by a tracked factory of their own
 * (not a connection's: the library's own memory is the connection's factory, and these are the caller's).
 *
 * The ownership contract of a write, as a test sees it:
 *  - bytes the caller wrote ([com.ditchoom.io.write] of a buffer, a datagram's payload) are BORROWED until the call returns: whatever the
 *    outcome (accepted, refused, deadline passed, cancelled) the buffer is still the caller's, still readable, and freed once, by the
 *    caller. [assertStillTheCallers] is that, and [assertAllBack] after the caller's own free says nothing was freed twice.
 *  - segments the caller wrote are TAKEN at the call, whatever the outcome: the library returns the run, once.
 *    [assertTheLibraryGaveBack] waits for it, woken by the give-back and bounded by [GUARD], never a sleep.
 */
class CallerPayloads {
    private val factory: TrackingBufferFactory = BufferPool.io.tracked(Capture.Site)

    /** A pooled buffer of [size] bytes holding [pattern] of `it + seed`, ready to be written. */
    fun payload(
        size: Int,
        seed: Int = 0,
    ): PlatformBuffer =
        factory.allocate(size.bytes).apply {
            repeat(size) { writeByte(pattern(it, seed)) }
            resetForRead()
        }

    /** The caller's own free: the only one there may be. */
    fun giveBack(buffer: PlatformBuffer) = buffer.freeIfNeeded()

    /**
     * [buffer] is still in the caller's hands after a write: counted out of the pool once, not freed or recycled by the library,
     * and its bytes are intact (a buffer the library had returned to the pool would fail a read or have been refilled).
     */
    fun assertStillTheCallers(
        why: String,
        buffer: PlatformBuffer,
        size: Int,
        seed: Int = 0,
    ) {
        assertEquals(1, factory.outstanding().handleCount, "$why: the caller's payload is out of the pool exactly once: ${factory.outstanding().describe()}")
        assertEquals(emptyList(), factory.misuse().map { it::class.simpleName }, "$why: the pool saw a misuse of the payload")
        val at = buffer.position()
        buffer.position(0)
        buffer.setLimit(size)
        for (i in 0 until size) assertEquals(pattern(i, seed), buffer.readByte(), "$why: byte $i of the payload changed")
        buffer.position(at)
    }

    /** After the caller's own [giveBack]: nothing is out, and nothing was freed twice or by a stranger. */
    fun assertAllBack(why: String) {
        assertTrue(factory.outstanding().isEmpty, "$why: the payload never came back to the pool: ${factory.outstanding().describe()}")
        assertEquals(emptyList(), factory.misuse().map { it::class.simpleName }, "$why: the pool saw a double or foreign free")
    }

    /** The library took the payload as segments: it gives the run back, once, and nobody frees it twice. */
    suspend fun assertTheLibraryGaveBack(
        why: String,
        within: Duration = GUARD,
    ) {
        val left = factory.awaitReturned(within)
        assertTrue(left.isEmpty, "$why: the library never gave back the run of segments it took: ${left.describe()}")
        assertEquals(emptyList(), factory.misuse().map { it::class.simpleName }, "$why: the run was freed twice or by a stranger")
    }

    private fun pattern(
        index: Int,
        seed: Int,
    ): Byte = (index + seed).toByte()

    companion object {
        /** Far above what any machine takes to give a run back: a bound for a wait woken by the give-back, never a pace. */
        val GUARD = 60.seconds
    }
}
