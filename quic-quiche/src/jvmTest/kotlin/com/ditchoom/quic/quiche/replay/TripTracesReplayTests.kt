package com.ditchoom.quic.quiche.replay

import com.ditchoom.quic.quiche.MigrationSimEnv
import com.ditchoom.quic.quiche.PairSession
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.core.observe.DriverCall
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.quic.quiche.jvmSimSkips
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.TraceEvent
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Plays every QUIC connection of a folder of which both ends were traced, HTTP/3's and WebTransport's among them, on a fresh quiche
 * pair. For traces of real devices, which stay outside the repository:
 *
 * ```
 * TRIP_RECORDINGS=<folder> ./gradlew :quic-quiche:jvmSimTest --tests '*TripTracesReplayTests' --rerun
 * ```
 *
 * It takes `trace-*-<five digits>.gz` parts and plain `.trace` files at any depth ([TripTraces]), each connection once, and is skipped
 * without a folder. A `TRIP` line says what came of each connection, the last ones count them. The test is red when a pair whose files
 * are of this recorder's edition leaves its recording; older ones lack inputs, and what they lack is told only. An end whose other end
 * was not traced cannot be played: quiche's bytes are encrypted, and only a pair makes them again. The options of the ends are the
 * trip's ([TripOptions]); `TRIP_CERTIFICATE=<path>` names a `<path>.crt` and `<path>.key` as long as the recorded server's. HTTP and
 * TCP recordings of a trip are played by `TripRecordingsReplayTests` of `:http-testkit`.
 */
class TripTracesReplayTests {
    private class Outcome(
        val said: String,
        val told: String,
        val reached: Int,
    )

    @Test
    fun everyConnectionTracedAtBothEndsPlaysToItsEnd() {
        val folder = System.getenv("TRIP_RECORDINGS").orEmpty()
        assumeTrue("TRIP_RECORDINGS names no folder", folder.isNotEmpty())
        val traces = TripTraces.of(File(folder))
        val counts = sortedMapOf<String, Int>()
        val wrong = ArrayList<String>()
        for (pair in traces.pairs) {
            val client = pair.client.events()
            val server = pair.server.events()
            val lacks = lacksOf(client, server)
            val lacking = lacks.ifEmpty { listOf(NOTHING) }.joinToString()
            val outcome = play(pair.client.name, client, server)
            val names = "${pair.client.name} with ${pair.server.name}"
            println("TRIP $names ${client.size}+${server.size} events ${outcome.said}${outcome.told}, lacks: $lacking")
            counts.merge("${outcome.said}, lacks: $lacking", 1, Int::plus)
            if (lacks.isEmpty() && outcome.said == LEFT) wrong += pair.client.name
        }
        counts.forEach { (what, count) -> println("TRIP TOTAL $count $what") }
        val alone = "${traces.clientsAlone} clients and ${traces.serversAlone} servers"
        println("TRIP TOTAL $alone without the other end, ${traces.noOpening} without a datagram")
        assertTrue(traces.pairs.isNotEmpty(), "no connection traced at both ends in the folder")
        assertEquals(emptyList(), wrong, "connections that lack nothing and leave their recording")
    }

    /** A pair that does not say whether it resumed a session, and leaves in its handshake as a fresh one, is played as a resumed one. */
    private fun play(
        name: String,
        client: List<TraceEvent>,
        server: List<TraceEvent>,
    ): Outcome {
        val fresh = play(name, client, server, PairSession.Fresh)
        val saysSession = client.has(DriverCall.Resumed) || server.has(DriverCall.Resumed)
        if (fresh.said != LEFT || saysSession || fresh.reached >= HANDSHAKE_EVENTS) return fresh
        val resumed = play(name, client, server, PairSession.Resumed)
        return if (resumed.reached > fresh.reached) resumed else fresh
    }

    private fun play(
        name: String,
        client: List<TraceEvent>,
        server: List<TraceEvent>,
        unsaid: PairSession,
    ): Outcome =
        when (val converted = TripOptions.convert(name, client, server, unsaid)) {
            is RecordingToRun.Converted.PayloadOverwritten -> unplayable("the ${converted.role} file lost a payload")
            is RecordingToRun.Converted.EventsLost -> unplayable("the ${converted.role} file lost events")
            is RecordingToRun.Converted.ClaimEnded -> unplayable("the ${converted.role} file says it is not whole")
            is RecordingToRun.Converted.NotUnderstood -> unplayable("the ${converted.role} file is a newer recorder's")
            is RecordingToRun.Converted.Run -> {
                // Where a file does not say which numbers were skipped, none is: a drawn skip is an input the recording never had.
                val saysSkips = listOf(client, server).all { editionOf(it) >= SKIPS_SAID }
                val run = if (saysSkips) converted.run else converted.run.skipping(emptySet(), emptySet())
                val report = recordedBlocking { replayRecording(environment(), run) }
                val lengths = (report.client.wrote + report.server.wrote).count { it.length != it.recordedLength }
                val other = ", $lengths datagrams of another length"
                when (val course = report.course) {
                    RunCourse.FollowedRecording -> Outcome("whole", other, Int.MAX_VALUE)
                    is RunCourse.FollowedToTheCut ->
                        Outcome(
                            "to the cut",
                            " (the file of ${course.role}'s other end stops)$other",
                            Int.MAX_VALUE,
                        )
                    is RunCourse.LeftRecording -> {
                        val divergence = course.divergence
                        val its = if (divergence.role == QuicRole.Client) client else server
                        val reached = its.count { it.at < divergence.at }
                        Outcome(LEFT, " at event $reached of ${its.size} of the ${divergence.role}: $divergence$other", reached)
                    }
                }
            }
        }

    /** quiche with the certificate TRIP_CERTIFICATE names: the length of the recorded server's decides when it first probes its path. */
    private fun environment(): MigrationSimEnv {
        val env = jvmMigrationSimEnv(jvmSimSkips())
        val certificate = System.getenv("TRIP_CERTIFICATE").orEmpty()
        return if (certificate.isEmpty()) {
            env
        } else {
            MigrationSimEnv(
                env.api,
                "$certificate.crt",
                "$certificate.key",
                env.codec,
                env.draws,
                env.skips,
            )
        }
    }

    private fun unplayable(why: String) = Outcome("not playable: $why", "", 0)

    private fun List<TraceEvent>.has(call: DriverCall) = any { it is TraceEvent.DriverCall && it.call == call.name }

    private fun editionOf(end: List<TraceEvent>): Long =
        end.filterIsInstance<TraceEvent.DriverCall>().firstOrNull { it.call == DriverCall.Edition.name }?.a ?: 0

    /** What recorders before this one's edition did not write. */
    private fun lacksOf(
        client: List<TraceEvent>,
        server: List<TraceEvent>,
    ): List<String> {
        val ends = listOf(client, server)
        val editions = ends.map(::editionOf)
        return listOfNotNull(
            "dry passes".takeIf { editions.any { it < 1 } },
            "skipped numbers".takeIf { editions.any { it < SKIPS_SAID } },
            "departures".takeIf { editions.any { it < 3 } },
            "first round trips".takeIf { ends.any { !it.has(DriverCall.FirstRtt) } },
        )
    }

    private companion object {
        const val NOTHING = "nothing"
        const val LEFT = "left"
        const val HANDSHAKE_EVENTS = 10
        const val SKIPS_SAID = 2L
    }
}
