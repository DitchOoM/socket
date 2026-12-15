package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.EvidenceWritten
import com.ditchoom.testkit.flight.RecordedFailure
import com.ditchoom.testkit.flight.recordedBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A test that owns its client loops closes them after its failure was written. The bundle still holds the client
 * loop's counts and recording, read from the loop's own thread while it ran, the server loop's, and each socket's
 * granted buffers beside the kernel's UDP counter deltas.
 */
class LoopEvidenceAtFailureTests {
    private val directory = Files.createTempDirectory("loop-evidence").toFile()
    private val settings = listOf("core.flight.dir", "core.flight.root")
    private val before = settings.associateWith { System.getProperty(it) }
    private val loops = LoopSet(1, stack = testNetStack)

    @BeforeTest
    fun into() {
        System.setProperty("core.flight.dir", directory.path)
        System.setProperty("core.flight.root", directory.path)
    }

    @AfterTest
    fun back() {
        loops.close()
        for ((key, value) in before) if (value == null) System.clearProperty(key) else System.setProperty(key, value)
        directory.deleteRecursively()
    }

    @Test
    fun aFailureWhileTheTestsOwnLoopRunsWritesThatLoopTheServersAndEverySocket() {
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedBlocking {
                    withCoreServer(onConnection = { }) { server ->
                        // A client loop of another test, or of this one, that ended while the evidence was kept: its end is written too,
                        // beside the loop that runs (run 49446333893, macOS: the previous test's loop ended in this one's window).
                        val ended = LoopSet(1, stack = testNetStack)
                        connectCore(server.port, loops = ended)
                        ended.close()
                        connectCore(server.port, loops = loops)
                        throw IllegalStateException("planted while the client's loop runs")
                    }
                }
            }
        val paths = assertIs<EvidenceWritten.Files>(failure.evidence).paths
        val clientLoops = paths.filter { Regex("\\.${LoopSet.THREAD_PREFIX}-\\d+\\.loop$").containsMatchIn(it) }.map { File(it).readText() }
        val text = clientLoops.single { it.startsWith("running at the failure: read from its own thread\n") }
        assertEquals(2, clientLoops.size, "the live loop and the one that ended: ${clientLoops.map { it.take(60) }}")
        assertTrue(Regex("^counts passes=[1-9]", RegexOption.MULTILINE).containsMatchIn(text), "the loop's counts: ${text.take(300)}")
        assertTrue(paths.any { it.endsWith(".$SERVER_THREAD.loop") }, "the server loop is written: $paths")
        assertTrue(
            Regex("startedAfterNanos=\\d+ longestPassNanos=[1-9]\\d*").containsMatchIn(text),
            "the loop's file says when its thread started and how long its longest pass ran: ${text.take(300)}",
        )
        val sockets = File(paths.single { it.endsWith(".sockets.txt") }).readText()
        assertTrue("client :" in sockets && "server :" in sockets, sockets)
        assertTrue(Regex("receive buffer asked \\d+ B, granted \\d+ B").containsMatchIn(sockets), sockets)
        val kernel = File(paths.single { it.endsWith(".kernel-udp.txt") }).readText()
        assertTrue("drop counters:" in kernel, kernel)
    }
}
