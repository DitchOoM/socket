package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.filesByName
import com.ditchoom.quic.quiche.core.testing.qlogsWritten
import com.ditchoom.quic.quiche.core.testing.requireQlog
import com.ditchoom.quic.quiche.core.testing.scratchDirectory
import com.ditchoom.quic.quiche.listQlogFiles
import com.ditchoom.quic.trace.QlogBudget
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QlogDirectory
import com.ditchoom.quic.trace.QlogEvent
import com.ditchoom.quic.trace.QlogPressure
import com.ditchoom.quic.trace.QlogTarget
import com.ditchoom.quic.trace.QuicConnectionCapture
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * A core connection's qlog stays inside its [QlogBudget] on disk, and every byte the budget drops is reported. quiche
 * writes the qlog itself, so this runs a real connection on each platform and measures the directory with the platform's
 * own file API afterwards: what is on disk is the verdict, never the directory's own accounts.
 */
@OptIn(ExperimentalAtomicApi::class)
class CoreQlogBudgetTests {
    @Test
    fun aConnectionWritingPastItsBudgetKeepsItsHeadAndItsLatestAndReportsEveryDrop() =
        recordedBlocking {
            if (!requireQlog("CoreQlogBudgetTests")) return@recordedBlocking
            val dir = scratchDirectory("core-qlog-budget")
            val reported = AtomicReference(emptyList<QlogEvent>())
            val budget =
                QlogBudget.of(
                    SEGMENT_BYTES.bytes,
                    connectionSegments = 3,
                    directoryBytes = (1024L * SEGMENT_BYTES).bytes,
                    directoryConnections = 8,
                )
            val directory =
                QlogDirectory(pathOf(dir), budget) { event ->
                    while (true) {
                        val current = reported.load()
                        if (reported.compareAndSet(current, current + event)) break
                    }
                }
            val capture =
                QuicTraceCapture.minting(
                    { QuicConnectionCapture(TraceSink { }, QlogTarget.Budgeted(directory, "conn-0001")) },
                    QlogDeclaration.Budgeted,
                )

            withCoreEchoServer(realClock) { server ->
                val client =
                    connectCore(
                        realClock,
                        server.port,
                        options = coreTestOptions.withTrace(Tracing.Captured(capture)),
                        loops = realClock.loops,
                    )
                val stream = client.connection.openStream()
                repeat(ECHOES) { n -> echoOver(stream, "echo-$n".encodeToByteArray()) }
                client.connection.close(QuicError.NoError)
                withTimeout(10.seconds) {
                    client.connection.coroutineContext.job
                        .join()
                }
            }

            qlogsWritten()
            judge(dir, budget, directory, reported.load())
        }

    private fun judge(
        dir: String,
        budget: QlogBudget,
        directory: QlogDirectory,
        events: List<QlogEvent>,
    ) {
        val onDisk =
            listQlogFiles(pathOf(dir)).filter {
                it.path.text
                    .fileName()
                    .startsWith("conn-0001")
            }
        val sizes =
            onDisk.associate { it.path.text.fileName() to it.bytes }.entries.sortedBy { it.key }.associate {
                it.key to
                    it.value
            }
        val dump = "on disk: $sizes\nevents:\n${events.joinToString("\n") { it.line }}"
        assertTrue(
            sizes.values.all { it <= (3 * SEGMENT_BYTES).bytes },
            "a qlog file outgrew its segment of $SEGMENT_BYTES bytes by more than twice: the record was not cut into segments.\n$dump",
        )
        assertTrue(sizes.size <= budget.connectionSegments, "more files than the connection keeps.\n$dump")
        assertEquals("conn-0001.sqlog", sizes.keys.first(), "the head, the handshake, is gone.\n$dump")
        assertTrue(
            PARAMETERS_SET in (filesByName(dir)["conn-0001.sqlog"] ?: ""),
            "the head does not hold the transport parameters.\n$dump",
        )
        val truncated = events.filterIsInstance<QlogEvent.Truncated>()
        assertTrue(truncated.isNotEmpty(), "the connection wrote past its budget and no drop was reported.\n$dump")
        assertTrue(truncated.all { it.pressure == QlogPressure.ConnectionSegments }, dump)
        for (drop in truncated) {
            assertTrue(
                drop.dropped.path.text
                    .fileName() !in sizes,
                "reported dropped but still on disk: ${drop.dropped}\n$dump",
            )
        }
        val retained = directory.retained().single { it.name == "conn-0001" }.files
        assertEquals(
            sizes.values
                .map {
                    it.inWholeBytes
                }.sum(),
            retained.map { it.bytes.inWholeBytes }.sum(),
            "the directory's accounts disagree with the disk.\n$dump",
        )
    }

    /** The file name after the path's last separator: `/`, or `\` where Windows lists the directory. */
    private fun String.fileName(): String = substringAfterLast('/').substringAfterLast('\\')

    private companion object {
        const val SEGMENT_BYTES = 32L * 1024L
        const val ECHOES = 600
        const val PARAMETERS_SET = "quic:parameters_set"
    }
}
