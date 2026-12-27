package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A system that takes no more datagrams stops everything the connection writes. Its recording says when its socket was full and when it
 * had room again: without the two lines a pause of the sender reads as a silent network.
 */
class SocketRoomRecordedTests {
    @Test
    fun theRecordingSaysWhenTheSocketWasFullAndWhenItHadRoomAgain() =
        VirtualPair.with(scenarioOptions) { pair ->
            serveEchoes(pair)
            pair.runFor(1.seconds)
            pair.clientSocketFull = true
            val fullAt = pair.now()
            var answered = 0
            launch { answered = pair.requestOnce(REQUEST, readWithin = 30.seconds) }
            pair.runFor(FULL_FOR)
            pair.clientSocketFull = false
            val freedAt = pair.now()
            pair.runUntil(within = 10.seconds) { answered == REQUEST }
            val sentAgainAt = pair.sentBy(End.Client, freedAt).first().at
            val gates = pair.recordedByClient().filterIsInstance<TraceEvent.SendGate>()
            assertEquals(listOf("Full", "Open"), gates.map { it.state }, "each move of the gate once: $gates")
            assertEquals((sentAgainAt - fullAt).nanoseconds, gates[1].at - gates[0].at, "when it was full, and when it took one again")
        }

    /** A socket that always has room leaves no line. */
    @Test
    fun aSocketThatAlwaysHasRoomRecordsNothingOfIt() =
        VirtualPair.with(scenarioOptions) { pair ->
            serveEchoes(pair)
            var answered = 0
            launch { answered = pair.requestOnce(REQUEST) }
            pair.runUntil(within = 5.seconds) { answered == REQUEST }
            assertEquals(emptyList(), pair.recordedByClient().filterIsInstance<TraceEvent.SendGate>())
        }

    private suspend fun VirtualPair.recordedByClient(): List<TraceEvent> {
        val recorded = ArrayList<TraceEvent>()
        var dumped = false
        kotlinx.coroutines.coroutineScope {
            launch {
                client.connection.dumpFlight(TraceSink { recorded += it })
                dumped = true
            }
            runUntil { dumped }
        }
        return recorded
    }

    private companion object {
        const val REQUEST = 200
        val FULL_FOR = 14.seconds
    }
}
