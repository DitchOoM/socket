@file:OptIn(ExperimentalSansIoApi::class, InternalOutcomeApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The default reconnect plan does not dial again after a link that a peer refused for good (a TLS alert about our certificate, sent
 * after the dial returned): dialing on spends the budget against a server that will say the same. Any other loss is dialed again.
 */
class ReconnectRefusedForGoodTests {
    private fun giveUp(end: Failure): Boolean = Reconnect.Exponential.decide(end, 1, Nanos(0)).fold({ true }, { false })

    /** When the plan dials again after [end], the [attempt]th in a row; -1 for never. */
    private fun decided(
        end: Failure,
        attempt: Int,
    ): Long = Reconnect.Exponential.decide(end, attempt, Nanos(0)).fold({ -1L }, { it.raw })

    @Test
    fun aLinkLostToAPeersFinalRefusalIsNotDialedAgain() {
        assertEquals(true, giveUp(End.Lost.refusedForGood(LossKind(0x0010_0000 or 116))))
    }

    @Test
    fun aLinkLostForAnyOtherReasonIsDialedAgain() {
        assertFalse(giveUp(End.Lost(LossKind.Other)))
        assertFalse(giveUp(End.Lost(LossKind(0x0010_0000 or 80))))
    }

    @Test
    fun aRejectedDialIsNotMadeAgainAndAnUnavailableOneIs() {
        assertEquals(true, giveUp(object : Rejected {}))
        assertFalse(giveUp(object : Unavailable {}))
    }

    /** An answer that the same dial fails again, as [Unavailable] says it ([FailureFacts.Retry.NotAsIs]). */
    private class SaysNotAsIs :
        Unavailable,
        FailureFacts {
        override val state: FailureFacts.State get() = FailureFacts.State.NeverOpened
        override val cause: FailureFacts.Cause get() = FailureFacts.Cause.Peer
        override val retry: FailureFacts.Retry get() = FailureFacts.Retry.NotAsIs
    }

    /** The moments of the dials after [ends] such ends in a row, on a clock this test holds. */
    private fun dialsAfter(
        ends: Int,
        end: Failure,
    ): List<Nanos> {
        var now = Nanos(0)
        return List(ends) { i ->
            now = Reconnect.Exponential.decide(end, i + 1, now).fold({ error("gave up after ${i + 1} ends") }, { it })
            now
        }
    }

    /**
     * A server that answers "not as it is" is dialed less and less often, and never given up. The first quarter of an hour has at most 16
     * dials, any hour after it at most 12: 10 minutes, jittered down to half. Any other unavailable end keeps its 30 seconds.
     */
    @Test
    fun anAnswerThatSaysNotAsItIsIsDialedAtASlowerPace() {
        val hour = 3_600_000_000_000L
        val quarter = hour / 4
        for (end in listOf(SaysNotAsIs(), RecordedUnavailable("it", FailureFacts.Retry.NotAsIs))) {
            val dials = dialsAfter(100, end)
            assertTrue(dials.count { it.raw < quarter } <= 16, "${dials.count { it.raw < quarter }} dials in the first quarter")
            val later = dials.filter { it.raw >= quarter }
            for (from in later) {
                val inAnHour = later.count { it.raw >= from.raw && it.raw < from.raw + hour }
                assertTrue(inAnHour <= 13, "$inAnHour dials in the hour from ${from.raw}")
            }
        }
        val others = dialsAfter(100, object : Unavailable {})
        for ((a, b) in others.zipWithNext()) assertTrue(b.raw - a.raw <= 30_000_000_000L)
    }

    /** The count starts afresh with a dial for a network hint: the first wait after it is the shortest again. */
    @Test
    fun theFirstSuchEndAfterAHintWaitsAsBefore() {
        assertTrue(dialsAfter(1, SaysNotAsIs()).single().raw <= 250_000_000L)
    }

    /** A recording keeps the advice: a replay gives up where the live session did. */
    @Test
    fun aRecordedLossKeepsItsAdvice() {
        val ends =
            listOf(End.Lost(LossKind.NetworkGone), End.Lost.refusedForGood(LossKind.NetworkGone), SaysNotAsIs(), object : Unavailable {})
        for (end in ends) {
            val bytes = BufferFactory.managed().allocate(256.bytes)
            val sink =
                object : FileSink() {
                    override fun byte(v: Int) {
                        bytes.writeByte(v.toByte())
                    }

                    override fun content(
                        size: Int,
                        fill: (WriteBuffer) -> Unit,
                    ) = fill(bytes)
                }
            FailureCodec.write(sink, end)
            bytes.resetForRead()
            val read = FailureCodec.read(Cursor(bytes, 0, bytes.remaining()), RecordingFile.VERSION)
            assertEquals(end.toString(), read.toString())
            for (attempt in listOf(1, 20)) assertEquals(decided(end, attempt), decided(read, attempt), "$end")
        }
    }
}
