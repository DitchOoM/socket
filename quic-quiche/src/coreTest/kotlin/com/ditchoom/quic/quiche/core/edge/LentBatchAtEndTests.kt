@file:OptIn(InternalBufferApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.quic.quiche.core.conn.LentAtEnd
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A batch's lease against the connection's end, in the one order each test names: every datagram lent is either taken by
 * the receiver, which frees it, or left for the connection to hand on to the receives after the end; the receiver takes
 * none once the end claimed the rest; and a handler that threw has let go of the rest, so the end hands none on.
 */
class LentBatchAtEndTests {
    private val slots = List(LENT) { Counted() }
    private val batch =
        LentBatch().apply {
            slots.forEach { add(it, LENGTH) }
            lease.lent()
            show()
        }

    @Test
    fun anEndBetweenTwoStepsLeavesTheRestToTheConnectionAndTheReceiverTakesNoMore() {
        assertTrue(batch.takeNext())
        assertSame(Pause.Kept, batch.pause(), "the receiver holds nothing between two steps")
        val at = batch.lease.ended()
        assertEquals(1, at.taken, "one was taken")
        assertEquals(LentAtEnd.ConnectionFrees, at.holder, "the receiver was not reading: the connection frees what it took")
        assertFalse(batch.takeNext(), "the connection owns the rest now")
        assertEquals(0, batch.unread())
        assertEquals(List(LENT) { 0 }, slots.map { it.frees }, "the receiver freed nothing it did not own")
    }

    @Test
    fun anEndWhileAStepReadsLeavesTheRestToTheConnectionAndTheReceiverFreesOnlyWhatItTook() {
        assertTrue(batch.takeNext())
        val at = batch.lease.ended()
        assertEquals(1, at.taken)
        assertEquals(LentAtEnd.ReceiverFrees, at.holder, "the receiver is still reading what it took")
        assertSame(Pause.Lost, batch.pause(), "its step returns: the end took the rest")
        assertEquals(listOf(1) + List(LENT - 1) { 0 }, slots.map { it.frees }, "only the datagram it took is its to free")
        assertEquals(0, batch.unread())
        assertFalse(batch.takeNext())
    }

    @Test
    fun anEndWhileTheBlockReadsThenAFailedTakeStillLeavesTheBlockToFreeWhatItTookWhenItReturns() {
        assertTrue(batch.takeNext())
        val at = batch.lease.ended()
        assertEquals(LentAtEnd.ReceiverFrees, at.holder, "the block is still reading what it took")
        assertFalse(batch.takeNext(), "the connection owns the rest now")
        batch.hide()
        assertEquals(listOf(1) + List(LENT - 1) { 0 }, slots.map { it.frees }, "the block returned: it frees the one it took, once")
    }

    @Test
    fun anEndBeforeTheFirstTakeLeavesEveryDatagramToTheConnection() {
        val at = batch.lease.ended()
        assertEquals(0, at.taken)
        assertFalse(batch.takeNext(), "the answer reached the receiver after the end")
        assertEquals(0, batch.unread())
        assertEquals(List(LENT) { 0 }, slots.map { it.frees })
    }

    @Test
    fun aHandlerThatThrewHasLetGoOfTheRestSoTheEndHandsNoneOn() {
        assertTrue(batch.takeNext())
        batch.hide()
        val at = batch.lease.ended()
        assertEquals(LENT, at.taken, "what the handler did not take was let go, not left for the end")
        assertEquals(LentAtEnd.ConnectionFrees, at.holder)
    }

    @Test
    fun aBlockThatReadEverythingLeavesNothingForTheEnd() {
        repeat(LENT) { assertTrue(batch.takeNext()) }
        batch.hide()
        val at = batch.lease.ended()
        assertEquals(LENT, at.taken)
        assertEquals(LentAtEnd.ConnectionFrees, at.holder, "the block returned: the connection frees what was read")
    }

    /** A buffer that counts its frees. */
    private class Counted(
        private val inner: PlatformBuffer = BufferFactory.managed().allocate(LENGTH.bytes),
    ) : PlatformBuffer by inner,
        BufferWrapper {
        var frees = 0
            private set

        override fun wrapped(): PlatformBuffer = inner

        override fun freeNativeMemory() {
            frees++
        }
    }

    private companion object {
        const val LENT = 3
        const val LENGTH = 4
    }
}
