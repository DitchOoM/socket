@file:OptIn(InternalSansIoApi::class)

package com.ditchoom.sansio

import com.ditchoom.outcome.End
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A callback set as the transfer ends is never lost silently: `onChange` answers [Subscribed.Live] (the end will be called) or
 * [Subscribed.TooLate] (it never is), exactly. The two steps of a subscription are run apart so each interleaving with the loop's end is forced.
 */
class TransferSubscribeTests {
    private val board = TransferBoard()
    private val calls = ArrayList<TransferState>()
    private val change = TransferChange { calls += it.state }

    @Test
    fun setBeforeTheEndIsLiveAndGetsTheEnd() {
        val m = board.meter()
        assertEquals(Subscribed.Live, m.progress.onChange(change))
        m.over(End.WeFinished)
        board.endPass()
        assertEquals(1, calls.size)
        assertIs<TransferState.Over>(calls.single())
    }

    @Test
    fun setAfterTheEndIsTooLateAndNeverCalled() {
        val m = board.meter()
        m.over(End.WeFinished)
        board.endPass()
        assertIs<Subscribed.TooLate>(m.progress.onChange(change))
        board.endPass()
        assertEquals(0, calls.size)
        assertEquals(TransferCallback.NotSet, m.progress.callback)
    }

    @Test
    fun theEndArrivesBetweenInstallAndCheckAndTheLoopCalledItFirst() {
        val m = board.meter()
        val installed = m.install(change)
        m.over(End.WeFinished)
        board.endPass()
        assertEquals(Subscribed.Live, m.confirm(change, installed))
        assertEquals(1, calls.size)
    }

    @Test
    fun theEndArrivesBetweenInstallAndCheckAndTheLoopHasNotCalledYet() {
        val m = board.meter()
        val installed = m.install(change)
        m.over(End.WeFinished)
        // The subscriber takes the callback back before the pass ends: it learns it is too late, and the pass finds nothing to call.
        assertIs<Subscribed.TooLate>(m.confirm(change, installed))
        board.endPass()
        assertEquals(0, calls.size)
    }
}
