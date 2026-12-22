package com.ditchoom.quic.quiche.replay

import com.ditchoom.quic.quiche.MigrationSimEnv
import com.ditchoom.quic.quiche.core.edge.CORE_TEST_IDLE
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.trace.TraceEvent
import org.junit.Assume
import java.io.File
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * `./gradlew replayRecording -Pfile=<a .client-N.trace or .server-N.trace of a failed QUIC test>` plays that trace pair here; every other
 * run skips it (gradle/failure-evidence.gradle.kts). The pair is the client trace and the server trace of the same test in the same
 * folder (the first of each when a test opened several connections). Both are converted to a run ([RecordingToRun], the conversion the
 * CI replay suites use for a core recording) and played through a fresh quiche pair on the recorded clock.
 *
 * What it reproduces of a red run: the order of the datagrams and timers each end handed quiche, and quiche's answers to them
 * (the packet types it wrote, when it was due, how each ended). What it cannot: thread races, the real UDP path, what the application
 * did between turns beyond the writes the trace holds. A file of a connection that ended before it sent any data converts to a run too.
 */
class KeptReplayTests {
    private fun envWith(certificate: String): MigrationSimEnv {
        val base = jvmMigrationSimEnv()
        val loader = MigrationSimEnv::class.java.classLoader

        fun path(name: String) =
            File(checkNotNull(loader.getResource("certs/$name")) { "no test certificate certs/$name" }.toURI()).absolutePath
        return MigrationSimEnv(base.api, path("$certificate.crt"), path("$certificate.key"), base.codec, base.draws)
    }

    private fun siblings(file: File): Pair<File, File>? {
        val name = file.name
        val method = Regex("""^(.*)\.(?:client|server)-\d+\.trace$""").matchEntire(name)?.groupValues?.get(1) ?: return null
        val all =
            file.parentFile
                .listFiles { f ->
                    f.name.startsWith("$method.") && f.name.endsWith(".trace")
                }.orEmpty()
                .sortedBy { it.name }
        val client = all.firstOrNull { ".client-" in it.name } ?: return null
        val server = all.firstOrNull { ".server-" in it.name } ?: return null
        return client to server
    }

    /**
     * What the two recordings say of each other, byte for byte: every datagram an end read was written by the other end, and every
     * payload is as long as its record says. A datagram read with no writer, or a payload cut or changed, is a recording that does
     * not hold together (removed, edited, or from two runs); a datagram written and never read is a loss, which is allowed.
     */
    private fun disagreements(
        client: List<TraceEvent>,
        server: List<TraceEvent>,
    ): List<String> {
        val problems = ArrayList<String>()
        for ((role, other, mine, theirs) in listOf(Quad("client", "server", client, server), Quad("server", "client", server, client))) {
            val written = theirs.filterIsInstance<TraceEvent.DgramOut>().groupingBy { it.payloadHex }.eachCount().toMutableMap()
            for (read in mine.filterIsInstance<TraceEvent.DgramIn>()) {
                val left = written[read.payloadHex] ?: 0
                if (left == 0) {
                    problems += "the $role read a ${read.len.inWholeBytes} B datagram at ${read.at} that the $other never wrote (removed from its trace, edited, or from another run)"
                } else {
                    written[read.payloadHex] = left - 1
                }
            }
            for (event in mine) {
                val (hex, len) =
                    when (event) {
                        is TraceEvent.DgramOut -> event.payloadHex to event.len.inWholeBytes
                        is TraceEvent.DgramIn -> event.payloadHex to event.len.inWholeBytes
                        else -> continue
                    }
                if (hex.length != len.toInt() * 2) problems += "the $role's datagram of $len B at ${event.at} holds ${hex.length / 2} B of payload"
            }
        }
        return problems
    }

    private class Quad(
        val role: String,
        val other: String,
        val mine: List<TraceEvent>,
        val theirs: List<TraceEvent>,
    ) {
        operator fun component1() = role

        operator fun component2() = other

        operator fun component3() = mine

        operator fun component4() = theirs
    }

    @Test
    fun theKeptTracePairReplays() =
        recordedBlocking {
            skipOnMissingNativeLib(KeptReplayTests::class) {
                val path = System.getProperty("core.replay.file").orEmpty()
                Assume.assumeTrue("no recording was given (-Pfile=<path>)", path.endsWith(".trace"))
                val pair = siblings(File(path))
                Assume.assumeTrue("$path is not a client or server trace of a failed test", pair != null)
                val (clientFile, serverFile) = pair!!
                val client = TraceEvent.parseAll(clientFile.readText())
                val server = TraceEvent.parseAll(serverFile.readText())
                val inconsistent = disagreements(client, server)
                if (inconsistent.isNotEmpty()) {
                    println("REPLAY RESULT DIFFERENT (quic trace pair ${clientFile.name} + ${serverFile.name}): the two recordings do not agree\n" + inconsistent.joinToString("\n") { "  $it" })
                }
                assertTrue(inconsistent.isEmpty(), "the two recordings do not agree with each other: $inconsistent")
                val converted =
                    RecordingToRun.convert(
                        name = clientFile.name.substringBeforeLast(".client-"),
                        alpn = coreTestOptions.applicationProtocols.single().name,
                        client = client,
                        server = server,
                        clientTransport = TransportSetup(idleTimeout = CORE_TEST_IDLE),
                        serverTransport = TransportSetup(idleTimeout = CORE_TEST_IDLE),
                    )
                val run = assertIs<RecordingToRun.Converted.Run>(converted, "the trace pair does not convert to a run: $converted").run
                // The modelled server serves one certificate and its handshake flight has that certificate's shape. The test suites serve one of two
                // (the RSA one the CI replays are made with, the pinned ECDSA one most core tests use): the replay tries them in that order and
                // reports the one the recording followed. A recording that follows neither diverges at the server's first flight: a setup difference.
                val attempts =
                    listOf("cert" to "RSA 2048", "pinned" to "ECDSA P-256").map { (name, label) ->
                        label to replayRecording(envWith(name), run)
                    }

                // A red run's recording is cut where the failure stopped it, so how each connection stood at its end may differ from what
                // the replay's complete conversation reaches: every datagram and timer followed, the ending not, is the replay of that cut.
                fun followedToTheEnd(report: RunReplayReport): Boolean =
                    when (val course = report.course) {
                        RunCourse.FollowedRecording -> true
                        is RunCourse.LeftRecording -> course.divergence is RunDivergence.EndsDifferently
                    }
                val followed = attempts.firstOrNull { followedToTheEnd(it.second) }
                val (certificate, report) = followed ?: attempts.first()
                val same = followed != null
                println(
                    "REPLAY RESULT ${if (same) "same" else "DIFFERENT"} (quic trace pair ${clientFile.name} + ${serverFile.name}, " +
                        "modelled server certificate $certificate):\n${report.describe()}" +
                        (
                            if (same &&
                                report.course != RunCourse.FollowedRecording
                            ) {
                                "  (every datagram and timer followed; the ending line above is the recording being cut where the test failed)\n"
                            } else {
                                ""
                            }
                        ) +
                        if (same) "" else "tried: ${attempts.map { it.first + " -> " + it.second.course }}\n",
                )
                val marker = System.getProperty("core.replay.marker").orEmpty()
                if (marker.isNotEmpty()) File(marker).also { it.parentFile.mkdirs() }.writeText("played quic trace pair\n")
                assertTrue(
                    same,
                    "the replay left the recording with every modelled certificate: ${attempts.map {
                        it.first + " -> " + it.second.course
                    }}\n${report.describe()}",
                )
            }
        }
}
