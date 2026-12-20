package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * RFC 9218 scheduling on a real quiche pair and a virtual clock ([QuichePairByHand]: nothing reaches the peer unless the test
 * hands it over), on every backend that runs it. The server queues several streams at once and its datagrams reach the client
 * one per virtual millisecond, which is the bottleneck: what a stream's urgency and incremental flag change is the order in
 * which its bytes get through, read off as the datagram each stream's bytes first and last arrived in. No wall clock is read.
 */
abstract class StreamPriorityTestSuite {
    internal abstract fun simEnv(): MigrationSimEnv

    @Test
    fun aMoreUrgentStreamIsSentBeforeALessUrgentOne() =
        pair { pair ->
            // Queued least urgent first, so only the priority can put the others ahead.
            val urgencies = mapOf(S0 to 6, S1 to 4, S2 to 2, S3 to 0)
            for ((stream, urgency) in urgencies) assertEquals(0, pair.streamPriority(pair.server, stream, urgency, incremental = false))
            val spans = pair.serveThroughBottleneck(urgencies.keys.toList())
            val byUrgency = urgencies.entries.sortedBy { it.value }.map { it.key }
            val finished = byUrgency.map { spans.getValue(it).last }
            assertEquals(finished.sorted(), finished, "streams finish in urgency order: $byUrgency, spans $spans")
            for ((first, second) in byUrgency.zipWithNext()) {
                assertTrue(
                    spans.getValue(first).last <= spans.getValue(second).first + 1,
                    "stream ${first.id} (urgency ${urgencies[first]}) goes out before ${second.id} (urgency ${urgencies[second]}): $spans",
                )
            }
        }

    @Test
    fun incrementalStreamsOfOneUrgencyInterleave() =
        pair { pair ->
            for (stream in listOf(S0, S1, S2)) assertEquals(0, pair.streamPriority(pair.server, stream, 3, incremental = true))
            val spans = pair.serveThroughBottleneck(listOf(S0, S1, S2))
            val latestStart = spans.values.maxOf { it.first }
            val earliestEnd = spans.values.minOf { it.last }
            assertTrue(latestStart < earliestEnd, "every incremental stream has begun before any has ended: $spans")
        }

    @Test
    fun wholeFirstStreamsOfOneUrgencyAreSentOneAfterAnother() =
        pair { pair ->
            for (stream in listOf(S0, S1, S2)) assertEquals(0, pair.streamPriority(pair.server, stream, 3, incremental = false))
            val spans = pair.serveThroughBottleneck(listOf(S0, S1, S2))
            val ordered = listOf(S0, S1, S2).map { spans.getValue(it) }
            for ((a, b) in ordered.zipWithNext()) {
                assertTrue(a.last <= b.first + 1, "a whole stream leaves before the next begins: $spans")
            }
        }

    @Test
    fun aStreamNeverPrioritizedHasQuichesOwnDefaultNotTheRfcOne() =
        pair { pair ->
            // quiche's default is incremental (urgency 127), where RFC 9218 says whole-first (urgency 3): a stream whose
            // order matters is prioritized, and StreamPriority.Default is stated, not assumed.
            val spans = pair.serveThroughBottleneck(listOf(S0, S1, S2))
            assertTrue(spans.values.maxOf { it.first } < spans.values.minOf { it.last }, "unprioritized streams interleave: $spans")
        }

    @Test
    fun aStreamRaisedMidTransferOvertakesTheOnesAheadOfIt() =
        pair { pair ->
            for (stream in listOf(S0, S1, S2)) assertEquals(0, pair.streamPriority(pair.server, stream, 3, incremental = false))
            val spans =
                pair.serveThroughBottleneck(listOf(S0, S1, S2)) { delivered ->
                    // S0 is sending and S2 waits behind S1: S2 becomes the most urgent.
                    if (delivered == RAISE_AT) assertEquals(0, pair.streamPriority(pair.server, S2, 0, incremental = false))
                }
            assertTrue(spans.getValue(S2).last < spans.getValue(S1).first + 2, "the raised stream finished before S1 began: $spans")
        }

    @Test
    fun anIncrementalStreamAmongWholeFirstOnesDoesNotHoldThemBack() =
        pair { pair ->
            assertEquals(0, pair.streamPriority(pair.server, S0, 3, incremental = false))
            assertEquals(0, pair.streamPriority(pair.server, S1, 3, incremental = true))
            assertEquals(0, pair.streamPriority(pair.server, S2, 5, incremental = false))
            val spans = pair.serveThroughBottleneck(listOf(S0, S1, S2))
            assertTrue(spans.getValue(S0).last <= spans.getValue(S2).first + 1, "urgency 3 goes before urgency 5: $spans")
            assertTrue(spans.getValue(S1).last <= spans.getValue(S2).first + 1, "urgency 3 goes before urgency 5: $spans")
        }

    /**
     * The server sends [streams], [BYTES] each, with their priorities as set; each datagram it writes reaches the client one
     * virtual millisecond after the one before (acknowledgements go back every [ACK_EVERY]). Answers, for each stream, the
     * first and last datagram (counted from 0) that brought it bytes.
     */
    private fun QuichePairByHand.serveThroughBottleneck(
        streams: List<QuicStreamId>,
        onDelivered: (Int) -> Unit = {},
    ): Map<QuicStreamId, IntRange> {
        for (stream in streams) {
            val queued = streamSend(server, stream, PAYLOAD, fin = true)
            assertEquals(BYTES, queued, "quiche took the whole payload of stream ${stream.id}")
        }
        val first = mutableMapOf<QuicStreamId, Int>()
        val last = mutableMapOf<QuicStreamId, Int>()
        val got = streams.associateWith { 0 }.toMutableMap()
        var delivered = 0
        var idle = 0
        while (got.values.any { it < BYTES } && idle < MAX_IDLE) {
            when (val written = sendOne(server)) {
                QuichePairByHand.Written.Nothing -> {
                    idle++
                    deliver(sends(client), server)
                    elapse(DEFAULT_PATH_LATENCY)
                }
                is QuichePairByHand.Written.One -> {
                    idle = 0
                    elapse(1.milliseconds)
                    deliver(listOf(written.datagram), client)
                    for (stream in streams) {
                        val read = readAll(client, stream).first
                        if (read > 0) {
                            if (stream !in first) first[stream] = delivered
                            last[stream] = delivered
                            got[stream] = got.getValue(stream) + read
                        }
                    }
                    delivered++
                    onDelivered(delivered)
                    if (delivered % ACK_EVERY == 0) deliver(sends(client), server)
                }
            }
        }
        assertTrue(got.values.all { it == BYTES }, "every stream arrived whole: $got after $delivered datagrams")
        return streams.associateWith { first.getValue(it)..last.getValue(it) }
    }

    /**
     * quiche takes no more into a stream than the congestion window allows, so a fresh connection holds a few packets and the
     * streams would never be queued together. A transfer on a stream of its own opens the window first.
     */
    private fun QuichePairByHand.growCongestionWindow() {
        var sent = 0
        var got = 0
        repeat(WARM_ROUNDS) {
            if (sent < WARM_BYTES) sent += streamSend(server, WARM, WARM_CHUNK, fin = false).coerceAtLeast(0)
            exchange(DEFAULT_PATH_LATENCY) { true }
            got += readAll(client, WARM).first
        }
        assertEquals(sent, got, "the warm-up transfer arrived whole")
        assertTrue(got >= WARM_BYTES, "the window has been driven by $got bytes")
    }

    private fun pair(run: (QuichePairByHand) -> Unit) {
        recordedTest {
            val pair = QuichePairByHand.open(simEnv(), migrationSimOptions())
            try {
                pair.handshakeUpToTheClientsFinished()
                pair.exchange(DEFAULT_PATH_LATENCY) { true }
                pair.growCongestionWindow()
                run(pair)
            } finally {
                pair.close()
            }
        }
    }

    private companion object {
        /** Server-initiated unidirectional streams: the server may send on them with no request from the client. */
        val S0 = QuicStreamId(3)
        val S1 = QuicStreamId(7)
        val S2 = QuicStreamId(11)
        val S3 = QuicStreamId(15)
        val WARM = QuicStreamId(19)
        const val WARM_BYTES = 512 * 1024
        const val WARM_ROUNDS = 60
        val WARM_CHUNK = "w".repeat(64 * 1024)
        const val BYTES = 12 * 1024
        val PAYLOAD = "p".repeat(BYTES)
        const val ACK_EVERY = 4
        const val MAX_IDLE = 200
        const val RAISE_AT = 3
    }
}
