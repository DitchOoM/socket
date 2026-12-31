@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network.recorded

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.network.BY_OFFER
import com.ditchoom.transport.network.Compared
import com.ditchoom.transport.network.Happened
import com.ditchoom.transport.network.MakesDecider
import com.ditchoom.transport.network.RouteFact
import com.ditchoom.transport.network.ToDo
import com.ditchoom.transport.network.Turn
import com.ditchoom.transport.network.choiceOf
import com.ditchoom.transport.network.compare
import com.ditchoom.transport.network.wrongDeciders
import java.io.File
import java.util.TreeMap
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Deciders of routes over the recordings of real phones, which are not in this repository: `./gradlew :transport-network:recordedRoutesTest
 * -PrecordedRoutes=<folder>`, the only task that runs this class. It writes what it saw to `-PrecordedRoutesReport=<file>`, with kinds of
 * networks and times from the connection's start, and nothing else of the recordings.
 *
 * To judge another decider, put it in place of the second [choiceOf] in [theDeciderOfTodayAgreesWithItself].
 */
class RecordedRoutesTests {
    private val folder =
        File(
            System.getProperty("route.recordings") ?: throw AssertionError("no folder of recordings was named: -PrecordedRoutes=<folder>"),
        )
    private val report = File(System.getProperty("route.report") ?: throw AssertionError("no file for the report was named"))

    private class Loaded(
        val connections: Map<LateAnswers, List<RecordedConnection>>,
        val refused: Map<String, Int>,
    )

    private val loaded: Loaded by lazy {
        val refused = TreeMap<String, Int>()
        val read =
            Recordings(folder)
                .all
                .parallelStream()
                .map(Recordings::read)
                .toList()
        for (one in read) (one.getValue(LateAnswers.WorkedOut) as? Read.Refused)?.let { refused.merge(it.why, 1, Int::plus) }
        Loaded(
            LateAnswers.entries.associateWith { late -> read.mapNotNull { (it.getValue(late) as? Read.Connection)?.it } },
            refused,
        )
    }

    private fun connections(late: LateAnswers): List<RecordedConnection> =
        loaded.connections
            .getValue(
                late,
            ).also { assertTrue(it.isNotEmpty(), "no connection could be read from the folder: ${loaded.refused}") }

    /** What a protocol that goes by an offer is told of the same networks: that it has an end the peer does not know, with each that carries. */
    private fun List<RouteFact>.toldTo(turn: Turn): List<RouteFact> =
        when (turn) {
            is Turn.OnMyOwn -> this
            is Turn.ByOffer ->
                flatMap {
                    if (it.what is Happened.Landed) {
                        listOf(
                            it,
                            RouteFact(it.at, it.sight, Happened.Untold),
                        )
                    } else {
                        listOf(it)
                    }
                }
        }

    @Test
    fun theDeciderOfTodayAgreesWithItself() {
        val text = StringBuilder()
        text.appendLine("Read: ${loaded.refused.entries.joinToString { "${it.value} refused (${it.key})" }}")
        for (late in LateAnswers.entries) {
            val all = connections(late)
            for ((name, some) in all.groupBy { "${it.device} ${it.build}" }.toSortedMap()) {
                val changed = some.count { it.changes() > 0 }
                val time =
                    some.sumOf {
                        it.until.raw -
                            it.facts
                                .first()
                                .at.raw
                    }
                val hours = "%.1f".format(time / HOUR)
                text.appendLine(
                    "$late $name: ${some.size} connections, $changed with a change, ${some.sumOf { it.changes() }} changes, $hours h",
                )
            }
            val tally = Tally()
            all.forEach { tally.add(it.tally) }
            tally.counts.forEach { (what, by) -> text.appendLine("  $by $what") }
            for (turn in TURNS) {
                val orders = TreeMap<String, Int>()
                var asked = 0
                val differences =
                    all.flatMap { one ->
                        one
                            .compared(turn, choiceOf(turn))
                            .also {
                                asked += it.asked
                                it.orders.forEach { (kind, by) -> orders.merge(kind, by, Int::plus) }
                            }.differences
                    }
                text.appendLine("$late ${turn.name()}: asked $asked times, ordered $orders, ${differences.size} differences from itself")
                assertEquals(emptyList(), differences.map { it.toString() })
            }
            text.appendLine(likeTheRecordedBuilds(all))
        }
        report.appendText(text.toString())
        println(text)
    }

    @Test
    fun whatAWrongDeciderIsFoundBy() {
        val unseen = ArrayList<String>()
        val text = StringBuilder("Wrong deciders: differences / connections with one\n")
        for (turn in TURNS) {
            for ((name, wrong) in wrongDeciders(turn)) {
                val found =
                    LateAnswers.entries.map { late ->
                        connections(late).map { it.compared(turn, wrong) }.filter { it.differences.isNotEmpty() }
                    }
                if (name in MUST_BE_FOUND && found.any { it.isEmpty() }) unseen += "${turn.name()}: $name"
                text.appendLine(
                    "${turn.name()}, $name: " +
                        LateAnswers.entries.zip(found).joinToString { (late, some) ->
                            "$late ${some.sumOf { it.differences.size }} / ${some.size}"
                        },
                )
                found
                    .flatten()
                    .minByOrNull {
                        it.differences
                            .first()
                            .before.size
                    }?.let { text.appendLine(it.differences.first()) }
            }
        }
        report.appendText(text.toString())
        println(text)
        assertEquals(emptyList(), unseen, "recordings that do not show these mistakes are no judge")
    }

    private fun RecordedConnection.compared(
        turn: Turn,
        other: MakesDecider,
    ): Compared = compare(facts.toldTo(turn), until, choiceOf(turn), other)

    private fun RecordedConnection.changes(): Int = tally.counts["platform names another network"] ?: 0

    private fun Turn.name(): String = if (this is Turn.OnMyOwn) "by itself" else "by an offer"

    /**
     * How often today's decider goes elsewhere where the recorded build opened a socket elsewhere, and the other way round. The builds are older, so this
     * is no verdict on either: it says whether the facts are such that a move is ordered where one was made.
     */
    private fun likeTheRecordedBuilds(all: List<RecordedConnection>): String {
        var both = 0
        var recordedOnly = 0
        var todayOnly = 0
        for (one in all) {
            val ordered = ArrayList<Nanos>()
            compare(one.facts, one.until, choiceOf(Turn.OnMyOwn), choiceOf(Turn.OnMyOwn)) { at, todo ->
                if (todo.any { it.goes() }) {
                    ordered +=
                        at
                }
            }
            both += one.moved.count { moved -> ordered.any { abs(it.raw - moved.raw) <= NEAR } }
            recordedOnly += one.moved.count { moved -> ordered.none { abs(it.raw - moved.raw) <= NEAR } }
            todayOnly += ordered.count { at -> one.moved.none { abs(it.raw - at.raw) <= NEAR } }
        }
        return "  sockets the recorded builds opened elsewhere: $both where today's orders one too, $recordedOnly where it does not; " +
            "ordered today alone: $todayOnly"
    }

    private fun ToDo.goes(): Boolean = this is ToDo.GoBeside || this is ToDo.GoHome || this is ToDo.OpenNewEnd

    private companion object {
        val TURNS = listOf(Turn.OnMyOwn, BY_OFFER)

        /** What any recordings must show to say anything of a decider: a pause, an order of two events, a word and a route that were lost. */
        val MUST_BE_FOUND = setOf("the first way back after 2 s", "StopBeforeBeside", "EverySecondHintLost", "RouteLost")
        const val HOUR = 3.6e12
        const val NEAR = 500_000_000L
    }
}
