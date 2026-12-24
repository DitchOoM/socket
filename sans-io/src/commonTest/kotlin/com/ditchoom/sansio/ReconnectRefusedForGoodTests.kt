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
import kotlin.time.Duration.Companion.minutes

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

    /** A server that was not trusted, where another network may lead to the right one; [says] is what its facts say of that. */
    private class NotTrusted(
        private val says: FailureFacts.Retry,
    ) : Rejected,
        FailureFacts {
        override val state: FailureFacts.State get() = FailureFacts.State.NeverOpened
        override val cause: FailureFacts.Cause get() = FailureFacts.Cause.Trust
        override val retry: FailureFacts.Retry get() = says
    }

    /** Never given up, a second look after half a minute at the earliest, then half as often each time to every 5 to 10 minutes, and the same when it is replayed or a loss. */
    @Test
    fun aServerThatIsNotTrustedIsLookedAtAgainSoonAndThenLessAndLess() {
        val minute = 60_000_000_000L
        val live = NotTrusted(FailureFacts.Retry.OnNetworkChange)
        for (end in listOf(live, RecordedRejected("it", FailureFacts.Retry.OnNetworkChange), live.asEnd())) {
            val waits = (listOf(Nanos(0)) + dialsAfter(100, end)).zipWithNext { a, b -> b.raw - a.raw }
            assertTrue(waits[0] in minute / 2..minute, "$waits")
            assertTrue(waits[1] in minute..2 * minute, "$waits")
            assertTrue(waits[2] in 2 * minute..4 * minute, "$waits")
            assertTrue(waits[3] in 4 * minute..8 * minute, "$waits")
            assertTrue(waits.drop(4).all { it in 5 * minute..10 * minute }, "$waits")
        }
    }

    /** What our own configuration makes impossible ends the session, whoever says it. */
    @Test
    fun aServerThatCanNeverBeTrustedEndsTheSession() {
        for (says in listOf(FailureFacts.Retry.NotAsIs, FailureFacts.Retry.Transient)) {
            assertTrue(giveUp(NotTrusted(says)), "a rejection that says $says")
            assertTrue(giveUp(NotTrusted(says).asEnd()), "a rejection that says $says")
        }
        assertTrue(giveUp(RecordedRejected("it", FailureFacts.Retry.NotAsIs)))
    }

    /** The observer hears a server that is not trusted as a problem, while the session waits and when it ends for it. */
    @Test
    fun aServerThatIsNotTrustedIsAProblemToTheObserverEveryTime() {
        val at = Where.Session("s#1")

        fun level(state: SessionState) = SessionChanged(state, at).level
        val live = NotTrusted(FailureFacts.Retry.OnNetworkChange)
        for (end in listOf(live, live.asEnd(), RecordedRejected("it", FailureFacts.Retry.OnNetworkChange))) {
            assertEquals(Level.Problem, level(SessionState.Waiting(1.minutes, end)))
            assertEquals(Level.Problem, level(SessionState.Closed(end)))
            assertEquals(
                Level.Problem,
                level(SessionState.Closed(BudgetSpent(end, 30, 1.minutes))),
                "the budget ended it, the server caused it",
            )
        }
        assertEquals(Level.Info, level(SessionState.Closed(BudgetSpent(End.Lost(LossKind.Other), 30, 1.minutes))))
        assertEquals(Level.Problem, level(SessionState.Closed(NotTrusted(FailureFacts.Retry.NotAsIs))))
        assertEquals(Level.Warning, level(SessionState.Waiting(1.minutes, End.Lost(LossKind.Other))))
        assertEquals(Level.Info, level(SessionState.Closed(End.WeFinished)))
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
            listOf(End.Lost(LossKind.NetworkGone), End.Lost.refusedForGood(LossKind.NetworkGone), SaysNotAsIs(), object : Unavailable {}) +
                listOf(
                    FailureFacts.Retry.OnNetworkChange,
                    FailureFacts.Retry.NotAsIs,
                ).flatMap { listOf(NotTrusted(it), NotTrusted(it).asEnd()) }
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
