package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.writeFully
import com.ditchoom.quic.quiche.QuicPathStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * RFC 9000 section 9.4: on a new path, whose address changed by more than a port, the congestion controller and the round-trip time
 * estimator start from their initial values. A client that has grown its window on a 10 ms, fast link moves to a 120 ms link of 5 Mbit
 * and back; each landing is read from quiche's own statistics of the active path, and the numbers are printed (`[fresh-path]`).
 */
class MovedPathStartsFreshVirtualTests {
    @Test
    fun theWindowAndTheRoundTripAreTheNewPathsOwnAfterAMoveFromAFastLinkToASlowOneAndBack() =
        VirtualPair.with(scenarioOptions, oneWay = FAST_ONE_WAY) { pair ->
            fastLink(pair)
            serveReads(pair)
            val uploading = upload(pair)
            pair.runFor(2.seconds)
            val grown = pair.active()
            println("[fresh-path] fast link before the move: cwnd ${grown.cwnd} rtt ${grown.rtt} min ${grown.minRtt} pmtu ${grown.pmtu}")
            assertTrue(grown.cwnd > INITIAL_WINDOWS * grown.pmtu, "the window did not grow on the fast link: ${grown.cwnd}")

            slowLink(pair)
            pair.moveNow()
            pair.landNextMove(10.seconds)
            val atSlowLanding = pair.active()
            println("[fresh-path] slow link at landing: cwnd ${atSlowLanding.cwnd} rtt ${atSlowLanding.rtt} min ${atSlowLanding.minRtt}")
            assertTrue(
                atSlowLanding.cwnd <= INITIAL_WINDOWS * atSlowLanding.pmtu,
                "the new path began with the old path's window, ${atSlowLanding.cwnd} bytes, not the initial ${INITIAL_WINDOWS * atSlowLanding.pmtu}",
            )
            pair.runFor(2.seconds)
            val slow = pair.active()
            println("[fresh-path] slow link 2 s later: cwnd ${slow.cwnd} rtt ${slow.rtt} min ${slow.minRtt}")
            assertTrue(
                slow.minRtt >= SLOW_ROUND_TRIP * 0.9,
                "the new path's smallest round trip, ${slow.minRtt}, is below the link's ${SLOW_ROUND_TRIP}: it carries the old path's",
            )

            fastLink(pair)
            pair.moveNow()
            pair.landNextMove(10.seconds)
            val atFastLanding = pair.active()
            println(
                "[fresh-path] fast link again at landing: cwnd ${atFastLanding.cwnd} rtt ${atFastLanding.rtt} min ${atFastLanding.minRtt}",
            )
            assertTrue(
                atFastLanding.cwnd <= INITIAL_WINDOWS * atFastLanding.pmtu,
                "the path back began with the slow path's window, ${atFastLanding.cwnd}",
            )
            pair.runFor(1.seconds)
            val fastAgain = pair.active()
            println("[fresh-path] fast link again 1 s later: cwnd ${fastAgain.cwnd} rtt ${fastAgain.rtt} min ${fastAgain.minRtt}")
            assertTrue(
                fastAgain.rtt < SLOW_ROUND_TRIP / 2,
                "the round trip estimate, ${fastAgain.rtt}, still carries the slow link's ${SLOW_ROUND_TRIP}",
            )
            uploading.cancel()
        }

    private fun VirtualPair.active(): QuicPathStats = clientPaths().first { it.active }

    private fun slowLink(pair: VirtualPair) {
        pair.oneWay = SLOW_ONE_WAY
        pair.link.bytesPerSecond(End.Server, SLOW_BYTES_PER_SECOND)
        pair.link.bytesPerSecond(End.Client, SLOW_BYTES_PER_SECOND)
    }

    private fun fastLink(pair: VirtualPair) {
        pair.oneWay = FAST_ONE_WAY
        pair.link.bytesPerSecond(End.Server, FAST_BYTES_PER_SECOND)
        pair.link.bytesPerSecond(End.Client, FAST_BYTES_PER_SECOND)
    }

    private fun CoroutineScope.serveReads(pair: VirtualPair) {
        launch {
            // swallowed-cause-ok: the read ends by an exception when the pair stops; the path statistics are what the test asserts
            runCatching {
                val server = pair.accept()
                val stream = server.acceptStream()
                while (true) {
                    when (val read = stream.read(1.hours).bufferOrNull()) {
                        is ReadBuffer -> read.freeIfNeeded()
                        else -> break
                    }
                }
            }
        }
    }

    /** A client that always has more to send: window and round trip are those of a transfer in full flow. */
    private fun CoroutineScope.upload(pair: VirtualPair) =
        launch {
            // swallowed-cause-ok: the upload ends by an exception when the pair stops; the path statistics are what the test asserts
            runCatching {
                val stream = pair.client.connection.openStream()
                while (true) {
                    val out = BufferPool.io.allocate(CHUNK.bytes)
                    try {
                        repeat(CHUNK) { out.writeByte(it.toByte()) }
                        out.resetForRead()
                        stream.writeFully(out, 1.hours)
                    } finally {
                        out.freeIfNeeded()
                    }
                }
            }
        }

    private companion object {
        val FAST_ONE_WAY = 5.milliseconds
        val SLOW_ONE_WAY = 60.milliseconds
        val SLOW_ROUND_TRIP = SLOW_ONE_WAY * 2

        /** 16 Mbit a second: a bottleneck the sender grows its window up to, so that nothing runs away on the virtual clock. */
        const val FAST_BYTES_PER_SECOND = 2_000_000L

        /** 5 Mbit a second. */
        const val SLOW_BYTES_PER_SECOND = 625_000L
        const val INITIAL_WINDOWS = 10L
        const val CHUNK = 64 * 1024
    }
}
