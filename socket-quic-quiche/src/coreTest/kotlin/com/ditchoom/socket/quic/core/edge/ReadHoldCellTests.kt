@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * The connection's end and a read, put in one order by hand: the end has published that the buffer keeps bytes and
 * has not yet told the connection, and a read is made at that moment.
 */
class ReadHoldCellTests {
    @Test
    fun aReadMadeBetweenTheEndsPublishAndItsNoticeIsLentTheKeptBytes() {
        val hold = HoldModel()
        hold.holds(10)
        var between: ReadNext = ReadNext.Busy
        hold.between = { between = hold.read(4) }
        hold.end()
        assertSame(HoldModel.LENT, between, "the read between the end's steps missed the kept bytes")
        assertIs<ReadHold.EndedKept>(hold.now())
        assertSame(HoldModel.LENT, hold.read(6))
        assertEquals(0, hold.endBeforeBytes.load())
        assertEquals(0, hold.seenTwice.load())
    }

    @Test
    fun aReadThatTakesEveryKeptByteBeforeTheEndsNoticeLeavesTheStreamRead() {
        val hold = HoldModel()
        hold.holds(10)
        hold.between = { hold.read(10) }
        hold.end()
        assertIs<ReadHold.Left>(hold.now())
        assertEquals(0, hold.unread.load(), "every kept byte was read, yet the stream is left unread")
    }

    @Test
    fun aBlockThatTakesEveryByteAndReturnsBeforeTheEndsNoticeLeavesTheStreamRead() {
        val hold = HoldModel()
        hold.holds(10)
        hold.lendsToBlock()
        hold.between = { hold.blockReturns(10) }
        hold.end()
        assertIs<ReadHold.Left>(hold.now())
        assertEquals(0, hold.unread.load(), "every lent byte was read, yet the stream is left unread")
    }
}
