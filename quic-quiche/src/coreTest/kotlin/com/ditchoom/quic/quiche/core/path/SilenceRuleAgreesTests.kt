package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.quiche.ACTIVE_PATH_INDEX_SHIFT
import com.ditchoom.quic.quiche.NO_ACTIVE_PATH
import com.ditchoom.quic.quiche.NO_RTT_NANOS
import com.ditchoom.quic.quiche.core.path.before.PathSilenceBefore
import com.ditchoom.quic.quiche.core.testing.AS_MEANT
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.time.WakeState
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** A client's silence over the rule it shares, beside the one it had of its own: the same news, wakes and pings, whatever comes in whatever order. */
class SilenceRuleAgreesTests {
    private class Facts : PathFacts by ClientMachineTests.Rig() {
        var index = 0L
        var expiries = 0L
        var roundTrip = NO_RTT_NANOS
        var hasPath = true

        override fun activeProbes() = ActiveProbes(if (hasPath) (index shl ACTIVE_PATH_INDEX_SHIFT) or expiries else NO_ACTIVE_PATH)

        override fun activeRttNanos() = roundTrip
    }

    private class Seen {
        val said = ArrayList<String>()
        var silent = 0
        var late = 0
    }

    private val facts = Facts()

    private fun rule() = SilenceRule(Silence.On, Span(30 * SECOND), PathNewsCell(), AS_MEANT)

    @Test
    fun whateverComesTheNewsAndTheWakesAreTheSame() {
        var silent = 0
        var late = 0
        repeat(RUNS) { seed ->
            val (now, before) = both(Random(seed))
            assertEquals(before.said, now.said, "seed $seed")
            silent += now.silent
            late += now.late
        }
        println("[silence rule] $RUNS orders of $STEPS, $silent times silent, $late times late")
        assertEquals(true, silent > RUNS && late > RUNS / 2, "the orders reach what they compare: $silent, $late")
    }

    private fun both(random: Random): Pair<Seen, Seen> {
        facts.index = 0L
        facts.expiries = 0L
        facts.hasPath = true
        facts.roundTrip = listOf(NO_RTT_NANOS, 20 * MS, 60 * MS, 250 * MS, 390 * MS, 900 * MS).random(random)
        val after = PathSilence(facts, rule())
        val before = PathSilenceBefore(facts, rule())
        val a = Seen()
        val b = Seen()
        var now = SECOND
        var data = 0L
        var pings = 0L
        val reach = listOf(60L, 300L, 1_100L).random(random)
        after.baseline()
        before.baseline()
        repeat(STEPS) {
            now += random.nextLong(1, reach) * MS
            val at = Nanos(now)
            when (random.nextInt(HEARD_ONE_IN)) {
                0 -> after.answered(at).also { before.answered(at) }
                1 -> after.newPath(at).also { before.newPath(at) }
                2 -> facts.index = 1L - facts.index
                3 -> facts.hasPath = !facts.hasPath
                4 -> after.socketGone(at).also { before.socketGone() }
                5 -> after.carried(at).also { before.carried(at) }
                in 6..15 -> facts.expiries += random.nextLong(1, 3)
                in 16..30 -> data++
                31 -> pings++
                else -> Unit
            }
            if (random.nextInt(3) > 0) {
                after.sample(at)
                before.sample(at)
            }
            after.handed(at, data, pings)
            before.handed(at, data, pings)
            after.verdict(at)
            before.verdict(at)
            val sinkA = WakeSink()
            val sinkB = WakeSink()
            after.offerWake(sinkA, 1)
            before.offerWake(sinkB, 1)
            a.said += "${after.now()} ${after.probe(at, 1, 0L)} ${sinkA.time()}"
            b.said += "${before.now()} ${before.probe(at, 1, 0L)} ${sinkB.time()}"
            if (after.unrecorded() == Unrecorded.Silent) a.silent++
            if (after.now() is PathNews.Late) a.late++
        }
        return a to b
    }

    private fun WakeSink.time(): Long =
        when (state()) {
            WakeState.Asked -> earliest().value
            WakeState.NotAsked -> -1L
        }

    private companion object {
        const val MS = 1_000_000L
        const val SECOND = 1_000 * MS
        const val RUNS = 4_000
        const val STEPS = 120
        const val HEARD_ONE_IN = 60
    }
}
