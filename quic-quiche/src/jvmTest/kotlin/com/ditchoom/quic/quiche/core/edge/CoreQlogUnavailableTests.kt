package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.qlogInThisBuild
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QlogTarget
import com.ditchoom.quic.trace.QuicConnectionCapture
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeFalse
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * The shipped QUIC engine is built without qlog, and a connection that asked for one is told so, typed: its trace carries
 * `QLOG_UNAVAILABLE` with the path (never `QLOG_REFUSED`, which means qlog exists and the path could not be opened), nothing
 * is written, and the connection runs on. On the diagnostic library (`jvmDiagTest`) the same request writes the file, which
 * [CoreQlogTests] reads; this class is for the build that ships.
 */
class CoreQlogUnavailableTests {
    @Test
    fun aClientThatAskedForAQlogOnTheShippedEngineIsToldItHasNoneAndCarriesOn() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreQlogUnavailableTests::class) {
                assumeFalse("this is the diagnostic engine: CoreQlogTests reads its qlog", qlogInThisBuild())
                val dir = Files.createTempDirectory("core-qlog-unavailable").toFile()
                val qlog = File(dir, "client.sqlog")
                val events = CopyOnWriteArrayList<TraceEvent>()
                val capture =
                    QuicTraceCapture.minting({
                        QuicConnectionCapture(
                            sink = TraceSink { events += it },
                            qlog = QlogTarget.File(pathOf(qlog.absolutePath)),
                        )
                    }, QlogDeclaration.NotBudgeted)
                withCoreEchoServer(realClock) { server ->
                    val client =
                        connectCore(
                            realClock,
                            server.port,
                            options = coreTestOptions.withTrace(Tracing.Captured(capture)),
                            loops = realClock.loops,
                        )
                    val stream = client.connection.openStream()
                    val payload = BufferFactory.Default.allocate(PAYLOAD.bytes).apply { repeat(PAYLOAD) { writeByte(7) } }
                    payload.resetForRead()
                    stream.writeAvailable(payload, 10.seconds)
                    val reply = stream.read(10.seconds)
                    val back = reply.bufferOrNull() ?: fail("the connection did not carry on after the qlog was unavailable")
                    back.freeIfNeeded()
                    client.connection.close(QuicError.NoError)
                    withTimeout(10.seconds) {
                        client.connection.coroutineContext.job
                            .join()
                    }
                }
                val unavailable = events.filterIsInstance<TraceEvent.QlogUnavailable>()
                assertEquals(listOf(qlog.absolutePath), unavailable.map { it.path.text }, "one typed outcome, naming the path asked for")
                assertTrue(events.none { it is TraceEvent.QlogRefused }, "an engine with no qlog does not refuse a path: $events")
                assertTrue(!qlog.exists(), "the shipped engine wrote $qlog")
            }
        }

    private companion object {
        const val PAYLOAD = 64
    }
}
