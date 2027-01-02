package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.quiche.core.path.Cadence
import com.ditchoom.quic.quiche.core.path.Pace
import com.ditchoom.quic.quiche.core.path.Questions
import kotlinx.coroutines.CoroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How often a path under test is asked while it does not answer. A question is 1,200 bytes, and RFC 9000 section 8.2.1 allows no more of
 * them than a new connection would send Initials: two for each wait, which is twice the one before. Asked once a second instead, a path on an uplink that
 * hardly moves is filled by the questions about it. The connection never ends in these runs, so silence alone sets the pace.
 */
class PathQuestionPaceTests {
    @Test
    fun aPathThatGoesSilentIsAskedEverMoreRarely() =
        silent { run ->
            run.pair.defaultDark = true
            Allowed(tenSeconds = 6, minute = 12, tenMinutes = 42)
        }

    @Test
    fun aMoveToANetworkThatCarriesNothingIsAskedEverMoreRarely() =
        silent(held = Held.ToInitials) { run ->
            run.pair.defaultDark = true
            run.monitor.names(STANDBY_CELLULAR)
            Allowed(tenSeconds = 6, minute = 11, tenMinutes = 41)
        }

    @Test
    fun aStandbyLinkThatCarriesNothingIsAskedEverMoreRarely() =
        silent(attached = true) { run ->
            run.pair.defaultDark = true
            run.pair.pinnedDark = true
            Allowed(tenSeconds = 6, minute = 11, tenMinutes = 41)
        }

    /** The acknowledgements of the path that carries declare each question on the other one lost: that is no reason to ask at their pace. */
    @Test
    fun aDeadPathBesideOneThatCarriesIsAskedAFewTimes() =
        silent(held = Held.ToInitials) { run ->
            run.pair.movePorts += DEAD_PORT
            run.pair.deadClientPorts += DEAD_PORT
            run.monitor.names(STANDBY_CELLULAR)
            Allowed(tenSeconds = 7, minute = 8, tenMinutes = 8)
        }

    /**
     * The uplink takes a minute and the downlink does not: what is asked before the first answer waits in the same queue. Nothing of the
     * client's is acknowledged, so the path is silent after 9 s though the server is heard, and asked from then on; the first
     * acknowledgement, after a minute, takes it back, and nothing more is asked. The number is exact: 22 before the rule, silent after 15.5 s.
     */
    @Test
    fun anUplinkThatHardlyMovesIsNotFilledWithQuestions() =
        silent { run ->
            run.pair.link.oneWay(End.Server, 60.seconds)
            Allowed(tenSeconds = 3, minute = 28, tenMinutes = 28, Counted.Exactly)
        }

    /**
     * The round trip of the old path has grown to seconds, so one validation lasts long: its questions grow rare within it. Each of the six
     * silences of the ten minutes has one, which lasts until the path answers something sent since, a minute later: 12 questions each. They were 24
     * in all when an acknowledgement of packets sent before the rebind ended it.
     */
    @Test
    fun aLongValidationAsksEverMoreRarely() =
        silent { run ->
            run.pair.link.oneWay(End.Server, 5.seconds)
            run.pair.runFor(40.seconds)
            run.pair.link.oneWay(End.Server, 60.seconds)
            Allowed(tenSeconds = 0, minute = 8, tenMinutes = 72)
        }

    /**
     * A link whose uplink has come to take a minute takes it from every port. Each silence asks for another port, which would answer as the next
     * acknowledgement that counts does; the path that carries is asked with it, answers first, and the connection stays.
     */
    @Test
    fun aLinkThatGrewSlowIsNotLeftForAPortAsSlow() =
        standbyRun(options, attached = false) { run ->
            run.pair.runFor(5.seconds)
            run.pair.link.oneWay(End.Server, 5.seconds)
            run.pair.runFor(40.seconds)
            run.pair.link.oneWay(End.Server, 60.seconds)
            val port = run.pair.clientPort()
            run.pair.runFor(10.minutes)
            assertEquals(port, run.pair.clientPort(), "the client left the port it was on for another on the same link")
        }

    /** RFC 9000 section 8.2.3: the data of any question sent proves the path, also once the client stopped waiting for it. */
    @Test
    fun anAnswerThatComesAfterTheValidationWasGivenUpStillCounts() {
        for (way in listOf(4.seconds, 8.seconds, 20.seconds, 40.seconds, 60.seconds)) {
            standbyRun(options, attached = false) { run ->
                run.stopEcho()
                run.pair.runFor(6.seconds)
                run.pair.deadClientPorts += run.pair.clientPort()
                run.pair.link.oneWay(End.Server, way)
                val from = run.pair.now()
                run.monitor.names(STANDBY_CELLULAR)
                run.pair.runUntil(within = 2.minutes) { run.pair.promotedAt > from }
                val took = (run.pair.now() - from)
                val first = (way + run.pair.link.oneWay(End.Client)).inWholeNanoseconds
                assertTrue(took <= first + PASS, "an uplink of $way: moved after ${took / 1_000_000} ms, not at the first answer")
            }
        }
    }

    /** Whatever the pace has come to, news of another network is acted on at once. */
    @Test
    fun aNetworkNamedAfterAMinuteOfSilenceCarriesOneRoundTripLater() =
        standbyRun(options, attached = false) { run ->
            run.pair.runFor(5.seconds)
            run.pair.defaultDark = true
            run.pair.runFor(65.seconds)
            run.pair.defaultDark = false
            run.monitor.names(STANDBY_CELLULAR)
            val from = run.pair.now()
            val heard = run.pair.clientRecvs
            run.pair.runUntil(within = 1.minutes) { run.pair.clientRecvs > heard }
            val took = run.pair.now() - from
            assertTrue(took <= run.pair.oneWay.inWholeNanoseconds * 2 + PASS, "an answer ${took / 1_000_000} ms after the news")
        }

    /**
     * Two questions for each expiry of an Initial's timer, spread over the time to the next one (RFC 9002 section 6.2.4): at no moment
     * were there more than a new connection's Initials.
     */
    @Test
    fun atNoMomentWereThereMoreQuestionsThanInitials() {
        var pace = Pace.begins(Nanos(0L))
        val asked = ArrayList<Long>()
        repeat(12) {
            asked += pace.next.value
            pace = pace.asked(pace.next, SEEN)
        }
        val first = asked[1]
        assertEquals(listOf(0L, 1L, 2L, 3L, 5L, 7L, 11L, 15L, 23L, 31L, 47L, 63L), asked.map { it / first })
        val initials = listOf(0L) + listOf(1L, 3L, 7L, 15L, 31L, 63L).flatMap { listOf(it, it) }
        for (at in asked.map { it / first }) {
            assertTrue(
                asked.count { it <= at * first } <= initials.count { it <= at },
                "at $at first waits",
            )
        }
    }

    /** Two questions in each first wait, however many reports come and whenever they do: one a report's, one the timer's. */
    @Test
    fun reportsNeverHaveMoreThanTwoQuestionsAskedInAFirstWait() {
        val first = Pace.begins(Nanos(0L)).let { it.asked(it.next, SEEN).next.value }
        val end = 60 * first
        for (every in listOf(first / 100, first / 3, first / 2 + 1, first - 1, first, first + 1, 3 * first / 2, 2 * first + 1)) {
            var pace = Pace.begins(Nanos(0L))
            val asked = ArrayList<Long>()
            var report = 0L
            while (report < end || pace.next.value < end) {
                if (pace.next.value <= report) {
                    asked += pace.next.value
                    pace = pace.asked(pace.next, SEEN)
                } else {
                    pace = pace.reported(Nanos(report))
                    report += every
                }
            }
            for (at in asked) assertTrue(asked.count { it in at until at + first } <= 2, "a report every $every: $asked")
            if (every < first) assertTrue(asked.size <= end / first + 2, "a stream, one every $every, asked ${asked.size} times")
        }
    }

    @Test
    fun aValidationAsksNothingThatCouldNotBeAnsweredBeforeItsEnd() {
        val pace = Pace.begins(Nanos(0L)).asked(Nanos(0L), SEEN)
        val end = Nanos(pace.next.value + ROUND_TRIP)
        assertEquals(pace.next, Cadence(pace, end, ROUND_TRIP, Nanos(0L)).challengeDue)
        val sooner = Nanos(end.value - 1L)
        assertEquals(sooner, Cadence(pace, sooner, ROUND_TRIP, Nanos(0L)).challengeDue)
    }

    @Test
    fun aReportAndAPacketOfThePeersBeginThePaceAgainAndNothingElseDoes() {
        val new = Pace.begins(Nanos(0L)).asked(Nanos(0L), SEEN)
        val first = new.next.value
        val slow = (1..6).fold(new) { pace, _ -> pace.asked(pace.next, SEEN) }
        val last = slow.next.value - 4 * first
        val reported = slow.reported(Nanos(last + 1L))
        assertEquals(Nanos(last + 1L), reported.next, "a report's question waits for nothing")
        assertFalse(reported.askedByQuiche(Questions(sent = 2L, received = 0L)), "what quiche asked before the report is not its question")
        val again = reported.asked(reported.next, SEEN).reported(Nanos(last + 2L))
        assertEquals(Nanos(last + 1L + first), again.next, "the next report's has to wait")
        assertEquals(
            Nanos(last + first),
            slow.heard(Questions(sent = 1L, received = 1L)).next,
            "the next question still waits for the answer to the last",
        )
        assertEquals(slow, slow.heard(SEEN), "a datagram that quiche did not take for the peer's says nothing")
        assertTrue(slow.askedByQuiche(Questions(sent = 2L, received = 0L)))
        assertFalse(slow.askedByQuiche(SEEN))
    }

    /** How many questions may leave within each span of the silence. */
    private class Allowed(
        val tenSeconds: Int,
        val minute: Int,
        val tenMinutes: Int,
        val counted: Counted = Counted.AtMost,
    )

    /** Whether fewer questions than those are as good. */
    private enum class Counted { AtMost, Exactly }

    private val options = STANDBY_OPTIONS.withIdleTimeout((IdleTimeout.After.of(2.hours) as IdleTimeout.After.Made.Ok).timeout)

    /** What bounds the questions of the first minute at each moment, besides their number. */
    private enum class Held { ByNumber, ToInitials }

    private fun silent(
        attached: Boolean = false,
        held: Held = Held.ByNumber,
        begins: suspend CoroutineScope.(StandbyRun) -> Allowed,
    ) = standbyRun(options, attached = attached) { run ->
        run.pair.runFor(5.seconds)
        val from = run.pair.now()
        val allowed = begins(run)
        run.pair.runFor(10.minutes)
        // The echoes are far smaller, and no other datagram has this size.
        val asked =
            run.pair
                .sentBy(End.Client, from)
                .filter { it.bytes.size == QUESTION }
                .map { it.at - from }

        fun within(span: Duration) = asked.count { it < span.inWholeNanoseconds }
        val counts = listOf(within(10.seconds), within(1.minutes), within(10.minutes))
        val said = "$counts questions in 10 s, 1 min and 10 min, at ${asked.map { it / 1_000_000 }} ms"
        println("[pace] $said")
        if (held == Held.ToInitials) {
            for (at in asked) {
                val since = at - asked.first()
                if (since >= 1.minutes.inWholeNanoseconds) break
                // One more than those: the first one lost is asked again at once.
                assertTrue(asked.count { it <= at } <= initialsWithin(since) + 1, "${at / 1_000_000} ms: $said")
            }
        }
        val numbers = listOf(allowed.tenSeconds, allowed.minute, allowed.tenMinutes)
        if (allowed.counted == Counted.Exactly) assertEquals(numbers, counts, said)
        assertTrue(counts[0] <= allowed.tenSeconds, said)
        assertTrue(counts[1] <= allowed.minute, said)
        assertTrue(counts[2] <= allowed.tenMinutes, said)
    }

    /** How many Initials a client without an answer has sent by [since] its first: two more at each expiry of a timer that doubles. */
    private fun initialsWithin(since: Long): Int {
        var sent = 1
        var expiry = NEW_PATH_PTO
        var wait = NEW_PATH_PTO
        while (expiry <= since) {
            sent += 2
            wait *= 2
            expiry += wait
        }
        return sent
    }

    private companion object {
        const val NEW_PATH_PTO = 999_000_000L
        const val QUESTION = 1_200
        const val DEAD_PORT = 61_000
        val SEEN = Questions(sent = 1L, received = 0L)
        const val ROUND_TRIP = 333_000_000L
        const val PASS = 10_000_000L
    }
}
