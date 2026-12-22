package com.ditchoom.quic.quiche.replay

import com.ditchoom.quic.quiche.core.edge.CORE_TEST_IDLE
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.trace.TraceEvent
import org.junit.Assume
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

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
    private fun siblings(file: File): Pair<File, File>? {
        val name = file.name
        val method = Regex("""^(.*)\.(?:client|server)-\d+\.trace$""").matchEntire(name)?.groupValues?.get(1) ?: return null
        val all = file.parentFile.listFiles { f -> f.name.startsWith("$method.") && f.name.endsWith(".trace") }.orEmpty().sortedBy { it.name }
        val client = all.firstOrNull { ".client-" in it.name } ?: return null
        val server = all.firstOrNull { ".server-" in it.name } ?: return null
        return client to server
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
                val report = replayRecording(jvmMigrationSimEnv(), run)
                val same = report.course == RunCourse.FollowedRecording
                println("REPLAY RESULT ${if (same) "same" else "DIFFERENT"} (quic trace pair ${clientFile.name} + ${serverFile.name}):\n${report.describe()}")
                val marker = System.getProperty("core.replay.marker").orEmpty()
                if (marker.isNotEmpty()) File(marker).also { it.parentFile.mkdirs() }.writeText("played quic trace pair\n")
                assertEquals(RunCourse.FollowedRecording, report.course, "the replay left the recording\n${report.describe()}")
            }
        }
}
