@file:OptIn(ExperimentalSansIoApi::class, InternalOutcomeApi::class)

package com.ditchoom.sansio

import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.UserAction
import com.ditchoom.outcome.Wait
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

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
    fun aWrongDialIsNotMadeAgainAndOneThatPassesIs() {
        assertEquals(true, giveUp(OfKind(FailureKind.wrongCall)))
        assertFalse(giveUp(OfKind(FailureKind.noConnection)))
    }

    /** A server that is full and says for how long is not asked before that, and one that says a year does not end the session. */
    @Test
    fun aToldTimeIsWaitedForBeforeTheUsualWait() {
        fun busy(wait: Duration) = FailureKind.busy(Wait.AtLeast(wait))
        for (attempt in listOf(1, 5, 30)) {
            val usual = decided(OfKind(FailureKind.busy), attempt)
            for (end in listOf(
                OfKind(busy(90.seconds)),
                AnswerOfKind(busy(90.seconds)),
                End.PeerClosed(RawCode.recorded(1013, busy(90.seconds)), PeerReason.None),
            )) {
                val wait = decided(end, attempt) - 90.seconds.inWholeNanoseconds
                assertTrue(wait in 125.milliseconds.inWholeNanoseconds..30.seconds.inWholeNanoseconds, "$end, attempt $attempt: $wait")
            }
            assertTrue(usual <= 30.seconds.inWholeNanoseconds)
            val aYear = decided(OfKind(busy(365.days)), attempt)
            assertTrue(aYear in 10.minutes.inWholeNanoseconds..(10.minutes + 30.seconds).inWholeNanoseconds, "$aYear")
            assertEquals(usual, decided(OfKind(busy((-1).seconds)), attempt))
        }
    }

    /** No protocol in common: the same answer until somebody changes the server. */
    private val sameAnswer = AnswerOfKind(FailureKind.declined)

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
     * A server whose answer stays the same is dialed less and less often, and never given up. The first quarter of an hour has at most 16
     * dials, any hour after it at most 12: 10 minutes, jittered down to half. What passes by itself keeps its 30 seconds.
     */
    @Test
    fun anAnswerThatStaysTheSameIsDialedAtASlowerPace() {
        val hour = 3_600_000_000_000L
        val quarter = hour / 4
        for (end in listOf(
            sameAnswer,
            RecordedAnswer("it", FailureKind.declined),
            OfKind(FailureKind.needsUser(UserAction.AllowCellular)),
        )) {
            val dials = dialsAfter(100, end)
            assertTrue(dials.count { it.raw < quarter } <= 16, "${dials.count { it.raw < quarter }} dials in the first quarter")
            val later = dials.filter { it.raw >= quarter }
            for (from in later) {
                val inAnHour = later.count { it.raw >= from.raw && it.raw < from.raw + hour }
                assertTrue(inAnHour <= 13, "$inAnHour dials in the hour from ${from.raw}")
            }
        }
        val others = dialsAfter(100, OfKind(FailureKind.noConnection))
        for ((a, b) in others.zipWithNext()) assertTrue(b.raw - a.raw <= 30_000_000_000L)
    }

    private val notTrusted = OfKind(FailureKind.notSecure)

    /** Never given up, a second look after half a minute at the earliest, then half as often each time to every 5 to 10 minutes, and the same when it is replayed or a loss. */
    @Test
    fun aServerThatIsNotTrustedIsLookedAtAgainSoonAndThenLessAndLess() {
        val minute = 60_000_000_000L
        for (end in listOf(notTrusted, notTrusted.asEnd(), End.Lost(LossKind(0x9000_7)))) {
            val waits = (listOf(Nanos(0)) + dialsAfter(100, end)).zipWithNext { a, b -> b.raw - a.raw }
            assertTrue(waits[0] in minute / 2..minute, "$waits")
            assertTrue(waits[1] in minute..2 * minute, "$waits")
            assertTrue(waits[2] in 2 * minute..4 * minute, "$waits")
            assertTrue(waits[3] in 4 * minute..8 * minute, "$waits")
            assertTrue(waits.drop(4).all { it in 5 * minute..10 * minute }, "$waits")
        }
    }

    /** What ended a link that was up is over with it, whatever its kind; what a peer says for good is not. */
    @Test
    fun aLinkThatWasUpIsDialedAgainUnlessThePeerSentUsAway() {
        val sentAway = RawCode.recorded(9, FailureKind.declined)
        for (end in listOf(
            End.WeClosed(EndCode.None),
            End.Overrun(Limit.MessageBytes, 9),
            End.Lost(LossKind.MessageBoundary),
            End.PeerFinished,
        )) {
            assertTrue(decided(end, 20) in 15_000_000_000L..30_000_000_000L, "$end")
        }
        for (end in listOf(
            End.PeerReset(sentAway),
            End.PeerClosed(sentAway, PeerReason.None),
            End.WeFinished,
            End.Threw(IllegalStateException()),
        )) {
            assertTrue(giveUp(end), "$end")
        }
    }

    /** The observer hears a server that is not trusted as a problem, while the session waits and when it ends for it. */
    @Test
    fun aServerThatIsNotTrustedIsAProblemToTheObserverEveryTime() {
        val at = Where.Session("s#1")

        fun level(state: SessionState) = SessionChanged(state, at).level
        for (end in listOf(notTrusted, notTrusted.asEnd())) {
            assertEquals(Level.Problem, level(SessionState.Waiting(1.minutes, end)))
            assertEquals(Level.Problem, level(SessionState.Closed(end)))
            assertEquals(
                Level.Problem,
                level(SessionState.Closed(BudgetSpent(end, 30, 1.minutes))),
                "the budget ended it, the server caused it",
            )
        }
        assertEquals(Level.Info, level(SessionState.Closed(BudgetSpent(End.Lost(LossKind.Other), 30, 1.minutes))))
        assertEquals(Level.Problem, level(SessionState.Closed(End.Lost(LossKind(0x9000_7)))))
        assertEquals(Level.Warning, level(SessionState.Waiting(1.minutes, End.Lost(LossKind.Other))))
        assertEquals(Level.Info, level(SessionState.Closed(End.WeFinished)))
    }

    /** The count starts afresh with a dial for a network hint: the first wait after it is the shortest again. */
    @Test
    fun theFirstSuchEndAfterAHintWaitsAsBefore() {
        assertTrue(dialsAfter(1, sameAnswer).single().raw <= 250_000_000L)
    }
}
