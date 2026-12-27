package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.IdleTimeout
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How soon a path under test is used once it answers, and what makes the client ask sooner: a packet of the peer's on the path does, a
 * datagram that anybody could have sent there does not.
 */
class PathQuestionSignTests {
    /** The new network is dark for a while after the move, as in a lift: it answers soon after it carries, however long that took. */
    @Test
    fun aNetworkMovedToInTheDarkAnswersSoonAfterItCarries() {
        val waits = ArrayList<Long>()
        for (dark in DARK_FROM..DARK_TO step DARK_STEP) {
            standbyRun(options, attached = false) { run ->
                run.pair.runFor(5.seconds)
                run.pair.defaultDark = true
                run.monitor.names(STANDBY_CELLULAR)
                run.pair.runFor(dark.milliseconds)
                run.pair.defaultDark = false
                val from = run.pair.now()
                val heard = run.pair.clientRecvs
                run.pair.runUntil(within = 1.minutes) { run.pair.clientRecvs > heard }
                waits += (run.pair.now() - from) / 1_000_000L
            }
        }
        assertTrue(waits.average() <= MEAN_WAIT, "a mean of ${waits.average()} ms: $waits")
        assertTrue(waits.max() <= MOST_WAIT, "at most ${waits.max()} ms: $waits")
    }

    /**
     * The answers to the client's first questions are lost and the server's own questions arrive, so the path is known to carry both ways: the
     * client goes on asking at the first pace, and its replies to the server's questions are not taken for questions of its own.
     */
    @Test
    fun aPathThePeerIsHeardOnIsAskedAtTheFirstPace() =
        standbyRun(options, attached = false) { run ->
            run.pair.runFor(5.seconds)
            run.pair.deadClientPorts += run.pair.clientPort()
            var answers = 0
            var answerAt = Long.MIN_VALUE
            run.pair.forge = { from, bytes ->
                val now = run.pair.now()
                if (from == End.Client && bytes.size == QUESTION) answerAt = now + run.pair.oneWay.inWholeNanoseconds
                val answer = from == End.Server && bytes.size >= QUESTION && now - answerAt in 0..PASS
                if (answer && answers++ < LOST_ANSWERS) run.pair.lose(End.Server, 1)
                bytes
            }
            val from = run.pair.now()
            run.monitor.names(STANDBY_CELLULAR)
            run.pair.runUntil(within = 1.minutes) { run.pair.promotedAt > from }
            val took = (run.pair.now() - from) / 1_000_000L
            val said = "landed $took ms after the move, asked at ${run.askedFrom(from)}"
            assertTrue(took <= HEARD_LANDS, said)
        }

    /** Every datagram that comes back is one the peer did not write: the path stays as silent as it was, and is asked ever more rarely. */
    @Test
    fun aDatagramThatIsNotThePeersDoesNotQuickenThePace() =
        standbyRun(options, attached = false) { run ->
            run.pair.runFor(5.seconds)
            run.pair.forge = { from, bytes -> if (from == End.Server && bytes.size >= QUESTION) ByteArray(bytes.size) else bytes }
            run.pair.link.oneWay(End.Server, 5.seconds)
            run.pair.runFor(40.seconds)
            val from = run.pair.now()
            run.monitor.names(STANDBY_CELLULAR)
            run.pair.runFor(1.minutes)
            val asked = run.askedFrom(from)
            assertTrue(asked.size <= 11, "asked ${asked.size} times in a minute: $asked")
        }

    private fun StandbyRun.askedFrom(from: Long) =
        pair.sentBy(End.Client, from).filter { it.bytes.size == QUESTION }.map { (it.at - from) / 1_000_000 }

    private val options = STANDBY_OPTIONS.withIdleTimeout((IdleTimeout.After.of(10.minutes) as IdleTimeout.After.Made.Ok).timeout)

    private companion object {
        const val QUESTION = 1_200
        const val PASS = 1_000_000L
        const val DARK_FROM = 500
        const val DARK_TO = 12_000
        const val DARK_STEP = 500
        const val MEAN_WAIT = 600.0
        const val MOST_WAIT = 1_500L
        const val LOST_ANSWERS = 4
        const val HEARD_LANDS = 3_500L
    }
}
