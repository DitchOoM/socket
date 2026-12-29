package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.NetworkState
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.quiche.core.conn.networkWork
import com.ditchoom.quic.quiche.core.path.NetworkChange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The system says something of its network just as a dark path carries again. The path a client is testing is asked in that moment, whatever
 * its pace had come to and however shortly before the last question was lost; a system that never stops talking is not asked for more
 * than two questions in each first wait. Real core on virtual time.
 */
class NewsAsksTests {
    /** The old network is gone: quiche carries on the new path at once, unvalidated, goes back when it fails, and tries it again. */
    @Test
    fun aPathMovedToInTheDarkIsAskedAsTheSystemSpeaks() =
        asked("moved to at once", TestedAs.Carrying, TestedAs.Stranded, TestedAs.Probed, begins = ::movedAtOnce)

    private suspend fun movedAtOnce(run: StandbyRun) {
        run.pair.deadClientPorts += run.pair.clientPort()
        run.pair.defaultDark = true
        // What was on its way arrives first: a datagram after the report would say that the old path answers.
        run.pair.runFor(100.milliseconds)
        run.monitor.state.value = NetworkState.Offline
        run.pair.runFor(500.milliseconds)
        run.monitor.names(STANDBY_CELLULAR)
    }

    /** Moved while the old path answers, and both go dark: the new path is only asked, and nothing is carried on it. */
    @Test
    fun aPathOnlyAskedIsAskedAsTheSystemSpeaks() =
        asked("asked beside the old path", TestedAs.Probed, TestedAs.Stranded, fedFrom = SILENT) { run ->
            run.monitor.names(STANDBY_CELLULAR)
            run.pair.runUntil { run.pair.clientSockets == 2 }
            run.pair.defaultDark = true
            run.pair.deadClientPorts += run.pair.clientPort()
        }

    /** No other socket can be had: the path that carries is all there is. */
    @Test
    fun aPathWithNoMoveIsSentToAsTheSystemSpeaks() {
        val took =
            DARK.map { dark ->
                untilLanded(dark, lands = { true }) { run ->
                    run.pair.refuseOpens = true
                    run.pair.defaultDark = true
                }
            }
        report("no move", took)
        assertTrue(took.max() <= PASS, "$took")
    }

    /**
     * A hundred reports a second for a minute, each kind there is: one question for each first wait, and never more than two in one. The feed
     * passes on one word in two seconds, which has its own question and the timer's after it. The path that carries is probed as rarely.
     */
    @Test
    fun aSystemThatNeverStopsTalkingIsNotAskedForMoreThanAPaceAtItsFirstWait() {
        val speakers =
            listOf(NetworkChange.News, NetworkChange.Usable, NetworkChange.Moved, NetworkChange.PinnedLost)
                .map { change -> Speaker("$change", FIRST_WAIT) { it.says(change) } } +
                Speaker("words through the feed", NEWS_PROBE_APART.inWholeNanoseconds / 2) { it.monitor.saysTheSame() }
        for (speaker in speakers) {
            standbyRun(options, attached = false) { run ->
                run.pair.runFor(5.seconds)
                run.pair.deadClientPorts += run.pair.clientPort()
                run.pair.defaultDark = true
                run.pair.runFor(3.seconds)
                run.monitor.names(STANDBY_CELLULAR)
                run.pair.runFor(20.seconds)
                val from = run.pair.now()
                repeat(6_000) {
                    speaker.speaks(run)
                    run.pair.runFor(10.milliseconds)
                }
                val sent = run.pair.sentBy(End.Client, from)
                val asked = sent.filter { it.bytes.size == QUESTION }.map { it.at - from }
                println("[news-asks] 100 ${speaker.name} a second: ${asked.size} questions in a minute, ${sent.size} datagrams in all")
                // A report's question and its probes, of two datagrams at most (RFC 9002 section 6.2.4), and as many of the timers'.
                val most = 6 * (1.minutes.inWholeNanoseconds / FIRST_WAIT + 1)
                assertTrue(sent.size <= most, "${speaker.name}: ${sent.size} datagrams in a minute, not $most")
                assertTrue(
                    asked.size <= 1.minutes.inWholeNanoseconds / speaker.apart + 2,
                    "${speaker.name}: ${asked.size} at ${asked.map { it / 1_000_000 }} ms",
                )
                for (at in asked) {
                    assertTrue(
                        asked.count { it in at until at + FIRST_WAIT } <= 2,
                        "${speaker.name}: ${asked.map { it / 1_000_000 }}",
                    )
                }
            }
        }
    }

    /**
     * The word comes 160 ms before the network carries, and none after it: its question is lost, and the next is a first
     * wait later, or two where quiche's own timer on that path came between them.
     */
    @Test
    fun aWordJustBeforeThePathCarriesCostsNoMoreThanTwoFirstWaits() {
        val took = DARK.map { untilLanded(it, { size -> size == QUESTION }, carriesAfter = 160.milliseconds, begins = ::movedAtOnce) }
        report("a word 160 ms too early", took)
        assertTrue(took.max() <= 2 * FIRST_WAIT, "ms after each length of dark: ${took.map { it / 1_000_000 }}")
    }

    /** Who reports without end, and how far [apart] the questions of a minute of it are at the closest. */
    private class Speaker(
        val name: String,
        val apart: Long,
        val speaks: (StandbyRun) -> Unit,
    )

    private fun asked(
        what: String,
        vararg met: TestedAs,
        fedFrom: Duration = Duration.ZERO,
        begins: suspend (StandbyRun) -> Unit,
    ) {
        val seen = HashSet<TestedAs>()
        val took = DARK.map { untilLanded(it, lands = { size -> size == QUESTION }, seen = { at -> seen += at }, begins = begins) }
        report(what, took)
        // What the platform says goes through the network feed, which acts on it from [fedFrom] on.
        val fed =
            DARK
                .filter {
                    it >= fedFrom
                }.map { untilLanded(it, { size -> size == QUESTION }, { run -> run.monitor.saysTheSame() }, begins = begins) }
        report("$what, through the feed", fed)
        assertEquals(met.toSet(), seen, "where the move stood as the system spoke")
        assertTrue(took.max() <= PASS, "$what, ms after each length of dark: ${took.map { it / 1_000_000 }}")
        assertTrue(fed.max() <= PASS, "$what, ms after each length of dark: ${fed.map { it / 1_000_000 }}")
    }

    /** Where a move stands: its path carries unvalidated, or is asked, or waits to be asked again. */
    private enum class TestedAs { Carrying, Probed, Stranded }

    private fun testedAs(marks: List<String>): TestedAs? =
        marks
            .mapNotNull {
                when (it) {
                    "Migrated" -> TestedAs.Carrying
                    "Moved", "Reprobed" -> TestedAs.Probed
                    "ProbeFailed" -> TestedAs.Stranded
                    else -> null
                }
            }.lastOrNull()

    private fun report(
        what: String,
        took: List<Long>,
    ) = println(
        "[news-asks] $what: mean ${took.average().toLong() / 1_000_000} ms, most ${took.max() / 1_000_000} ms: ${took.map {
            it / 1_000_000
        }}",
    )

    /** How long after the report, which comes as the network carries again after [dark], the first datagram that [lands] left. */
    private fun untilLanded(
        dark: Duration,
        lands: (Int) -> Boolean,
        speaks: (StandbyRun) -> Unit = { it.says(NetworkChange.News) },
        seen: (TestedAs) -> Unit = {},
        carriesAfter: Duration = Duration.ZERO,
        begins: suspend (StandbyRun) -> Unit,
    ): Long {
        var took = 0L
        standbyRun(options, attached = false) { run ->
            run.pair.runFor(5.seconds)
            begins(run)
            run.pair.runFor(dark)
            testedAs(run.pair.marks(this))?.let(seen)
            val from = run.pair.now()
            if (carriesAfter == Duration.ZERO) run.pair.defaultDark = false
            speaks(run)
            run.pair.runFor(carriesAfter)
            run.pair.defaultDark = false

            fun landed() = run.pair.receivedAtServer.firstOrNull { it.at >= from && lands(it.size) }
            run.pair.runUntil(within = 1.minutes) { landed() != null }
            took = checkNotNull(landed()).at - from - run.pair.oneWay.inWholeNanoseconds
        }
        return took
    }

    private fun StandbyRun.says(change: NetworkChange) =
        pair.client.parts.conn
            .submit(networkWork(change))

    private val options =
        STANDBY_OPTIONS
            .withStandbyLink(StandbyLink.DefaultLinkOnly)
            .withIdleTimeout((IdleTimeout.After.of(10.minutes) as IdleTimeout.After.Made.Ok).timeout)

    private companion object {
        val DARK = (listOf(500, 800, 1_000, 1_500) + (2_000..60_000 step 1_450)).map { it.milliseconds }

        /** By then the old path, which carries on, was read silent: until then it is not known that it does not answer. */
        val SILENT = 5.seconds
        const val QUESTION = 1_200
        const val PASS = 2_000_000L

        /** How long the first question of a pace waits for its answer. */
        const val FIRST_WAIT = 1_123_875_000L
    }
}
