package com.ditchoom.quic.quiche.trace

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trace.RecordingWrites
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.TraceEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** A real connection's recording at its end, on every platform with an engine: whole in its sink, and its capture's memory given back. */
class CaptureEndTests {
    @Test
    fun aClosedConnectionIsWholeInItsSinkWhenItEndedAndItsCaptureHoldsNothing() =
        recordedBlocking {
            for (writes in listOf(memoryOfItsOwn(), RecordingWrites.Through)) {
                // A list for each event: the linger still records what it sends after the close returned.
                val seen = MutableStateFlow(emptyList<TraceEvent>())
                val capture = QuicTraceCapture.sharing { event -> seen.update { it + event } }.withWrites(writes)
                withCoreEchoServer(realClock) { server ->
                    val client =
                        connectCore(
                            realClock,
                            server.port,
                            options = coreTestOptions.withTrace(Tracing.Captured(capture)),
                            loops = realClock.loops,
                        )
                    when (writes) {
                        is RecordingWrites.Gathered -> assertEquals(1, live(writes), "the connection records under it")
                        is RecordingWrites.Through -> Unit
                    }
                    withTimeout(HANG_GUARD) {
                        client.connection.close(QuicError.NoError)
                        client.connection.edge.freed
                            .await()
                    }
                    val atTheClose = seen.value
                    val states = atTheClose.filterIsInstance<TraceEvent.State>()
                    assertTrue(states.any { "Closed" in it.name }, "$writes: the close is in the sink once the connection ended: $states")
                    assertTrue(atTheClose.any { it is TraceEvent.DgramOut }, "$writes: with its datagrams")
                }
                if (writes is RecordingWrites.Gathered) withTimeout(HANG_GUARD) { Quiche.awaitMemoryBack(writes) }
            }
        }

    private companion object {
        val HANG_GUARD = 60.seconds
    }
}
