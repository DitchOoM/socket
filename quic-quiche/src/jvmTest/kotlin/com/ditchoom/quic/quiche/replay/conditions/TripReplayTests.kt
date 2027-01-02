package com.ditchoom.quic.quiche.replay.conditions

import com.ditchoom.quic.quiche.replay.conditions.TripScripts.OpeningPace
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The phone's eight silences ([TripScripts]) replayed against the core on virtual time: how long is each one with the code as it stands, and
 * of the longest, which of the openings the phone's other connections had in the cellular network the connection used, and how soon after it began.
 * [theTripsAreMeasured] prints one `TRIP` line per trip and variant and one `OPENING` line per opening, and asserts only that each replay ran; the
 * numbers are what a change to the code is compared by, and the recorded silence stands beside each. The assertions on them are in
 * [TripRepairsTests].
 *
 * Assumptions, stated beside every number: the fixtures hold the phone's side only, and a datagram sent into a span without an answer is lost in one
 * run and held until the span ends in the other. Which is nearer to what happened differs by trip ([TripScripts] says it, from the server's capture).
 * That a socket opened beside the carrying one got through whenever a fresh connection of the phone's did is an assumption;
 * [TripScripts.serverSaw] is what the server saw instead.
 */
class TripReplayTests {
    @Test
    fun theTripsAreMeasured() {
        for (idle in listOf(AS_WALKED, AS_LIVED)) {
            for (outage in OutageIs.entries) {
                for (trip in TripScripts.all) {
                    if (trip.name == LONGEST) continue
                    report(trip, outage, idle, pace = null)
                }
                for (trip in TripScripts.all.filter { it.name == LONGEST }) {
                    report(trip, outage, idle, pace = null)
                    for (pace in OpeningPace.entries) report(trip, outage, idle, pace)
                }
            }
        }
    }

    /** The longest trip second by second, for reading what a variant did: sends (on a socket a move opened, in brackets), arrivals, answered echoes. */
    @Test
    fun theLongestTripSecondBySecond() {
        for (outage in OutageIs.entries) {
            for (trip in TripScripts.all.filter { it.name == LONGEST || it.name == "EP3" }) {
                val base = trip.conditions.copy(outage = outage, idleTimeout = AS_LIVED)
                val conditions = if (trip.name == LONGEST) TripScripts.withOpenings(base, OpeningPace.Quick) else base
                val replayed = ConditionReplay(conditions).run()
                val move = TripScripts.moveAt(conditions)
                val rows = StringBuilder()
                var second = 0
                val last = ((replayed.outcome as? Outcome.Ended)?.at ?: conditions.runFor) - move
                while (second.seconds <= last) {
                    val from = move + second.seconds
                    val until = from + 1.seconds
                    val sends = replayed.clientSends.withIndex().filter { it.value >= from && it.value < until }
                    val moved = sends.count { replayed.clientSendsMoved.getOrElse(it.index) { false } }
                    val arrivals = replayed.clientArrivals.count { it >= from && it < until }
                    val echoes = replayed.echoes.count { it.answeredAt >= from && it.answeredAt < until }
                    val gate = conditions.socketFull.any { from >= it.from && from < it.until }
                    val flowing = conditions.link.firstOrNull { from >= it.from && from < it.until } is LinkWindow.Flowing
                    rows.append("$second:${if (flowing) "F" else "-"}${if (gate) "G" else "-"}s${sends.size}($moved)a${arrivals}e$echoes ")
                    second++
                }
                println("SECONDS ${trip.name} ${trip.lane} outage=${outage.name}: $rows")
                println(
                    "NEWS ${trip.name} ${trip.lane} outage=${outage.name}: ${replayed.news.map { it.phase + "@" + (it.at - move).text() }}",
                )
                println(
                    "HANDOFFS ${trip.name} ${trip.lane} outage=${outage.name}: ${replayed.handOffs.filter {
                        it.at - move > 49.seconds && it.at - move < 56.seconds
                    }.map { it.phase + "@" + (it.at - move).text() }}",
                )
                println(
                    "MARKS ${trip.name} ${trip.lane} outage=${outage.name}: ${replayed.pathMarks.filter {
                        it.phase != "Challenged" && it.phase != "Reprobed" && it.phase != "ProbeFailed"
                    }.map { it.phase + "@" + (it.at - move).text() }}",
                )
            }
        }
    }

    private fun report(
        trip: Trip,
        outage: OutageIs,
        idle: Duration,
        pace: OpeningPace?,
    ) {
        val base = trip.conditions.copy(outage = outage, idleTimeout = idle)
        val conditions = if (pace == null) base else TripScripts.withOpenings(base, pace)
        val replayed = ConditionReplay(conditions).run()
        val move = TripScripts.moveAt(conditions)
        val dark = TripMeasure.dark(replayed, move)
        val tag = "${trip.name} ${trip.lane} outage=${outage.name} idle=${idle.text()} openings=${pace?.name ?: "none"}"
        println(
            "TRIP $tag dark=${dark.text()} recorded=${trip.recordedDark.text()} ${TripMeasure.ending(replayed)} " +
                "opened=${replayed.opened.map { (it - move).text() }} sentSilent=${TripMeasure.sentWhileSilent(replayed, move)}",
        )
        for ((n, opening) in conditions.openings.withIndex()) {
            println("OPENING $tag n=${n + 1} ${TripMeasure.use(replayed, opening, move)}")
        }
    }

    private companion object {
        const val LONGEST = "EP7"

        /** The idle timeout the walks ran with: a connection that hears nothing for this long ends. */
        val AS_WALKED = 30.seconds

        /**
         * Longer than any silence: the recorded connections were not ended by idling in any of the silences, though their own datagrams could not all be
         * scripted (what the peer sent at each moment depends on its state, which the phone's recording does not hold); so a replay that ends on its idle
         * timeout where the recorded one lived says nothing of the silence. Both are measured.
         */
        val AS_LIVED = 600.seconds
    }
}

internal fun Duration.text(): String = "%.1fs".format(toDouble(kotlin.time.DurationUnit.SECONDS))

/** What a replay of a trip shows, read from what it recorded. */
internal object TripMeasure {
    class Dark(
        val longest: Duration,
        /** No echo was answered from where it began to the end of the run: the silence is at least this. */
        val toTheEnd: Boolean,
    ) {
        fun text() = (if (toTheEnd) ">=" else "") + longest.text()
    }

    /** The longest time between two answered echoes that covers the move or follows it, or from the last answer to the end. */
    fun dark(
        replayed: Replayed,
        move: Duration,
    ): Dark {
        val answers = replayed.echoes.map { it.answeredAt }
        val end = (replayed.outcome as? Outcome.Ended)?.at ?: replayed.conditions.runFor
        var longest = Duration.ZERO
        for ((a, b) in answers.zipWithNext()) if (b > move) longest = maxOf(longest, b - a)
        val tail = end - (answers.lastOrNull() ?: Duration.ZERO)
        return if (tail > longest && tail > 2.seconds) Dark(tail, toTheEnd = true) else Dark(longest, toTheEnd = false)
    }

    fun ending(replayed: Replayed): String =
        when (val outcome = replayed.outcome) {
            is Outcome.Survived -> "survived echoes=${outcome.echoes}"
            is Outcome.Ended -> "ENDED ${outcome.end.simpleName} at ${outcome.at.text()} echoes=${outcome.echoes}"
        }

    /** How many datagrams the client sent from the move to the end of the recorded silence's last second, a count of sends while nothing answered. */
    fun sentWhileSilent(
        replayed: Replayed,
        move: Duration,
    ): Int = replayed.clientSends.count { it > move }

    /** What became of [opening]: the first datagram the client sent into it, the first it heard back and the first echo answered, each after the opening began. */
    fun use(
        replayed: Replayed,
        opening: TimeSpan,
        move: Duration,
    ): String {
        val sent = replayed.clientSends.firstOrNull { it >= opening.from && it < opening.until }
        val heard = replayed.clientArrivals.firstOrNull { it >= opening.from && it <= opening.until }
        val echo = replayed.echoes.firstOrNull { it.answeredAt >= opening.from && it.answeredAt <= opening.until }
        val sends = replayed.clientSends.count { it >= opening.from && it < opening.until }
        val used = if (heard != null) "USED" else "NOT USED"

        fun after(at: Duration?) = if (at == null) "never" else "+" + (at - opening.from).text()
        return "[${(opening.from - move).text()}..${(opening.until - move).text()}] $used firstSend=${after(
            sent,
        )} firstHeard=${after(heard)} " +
            "firstEchoAnswered=${after(echo?.answeredAt)} sends=$sends"
    }
}
