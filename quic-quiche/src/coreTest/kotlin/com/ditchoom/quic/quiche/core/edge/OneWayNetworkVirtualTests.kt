package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.quiche.core.path.PathNews
import com.ditchoom.quic.quiche.core.path.SilenceThreshold
import com.ditchoom.quic.quiche.core.udp.SocketPin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A network that brings what the server sends and loses what the client sends, on a real core pair on virtual time: the client hears its peer
 * all the time, and only the missing acknowledgements say that nothing of its own arrives.
 */
class OneWayNetworkVirtualTests {
    @Test
    fun aNetworkThatOnlyBringsIsLeftForTheOther() =
        standbyRun { run ->
            val pushing = run.pushing(this)
            run.pair.runFor(5.seconds)
            run.pair.defaultMute = true
            val from = run.pair.now()
            run.pair.runFor(7.seconds)
            assertIs<SocketPin.Default>(run.carried.pin, "left before it was sure")
            run.pair.runUntil(within = 10.seconds) { run.carried.pin is SocketPin.Network }
            val took = run.pair.now() - from
            pushing.cancel()
            println("[one way] left ${took / NANOS_PER_MILLI} ms after the client's direction stopped")
            // The peer's last acknowledgement may be a second old when it is counted; then one write, and the new path's own round trip.
            val latest = SilenceThreshold.SHIPPED.proofTime + 1.seconds + 500.milliseconds
            assertTrue(took <= latest.inWholeNanoseconds, "left after ${took / NANOS_PER_MILLI} ms")
        }

    /** Five seconds of it are ridden out: nothing moves, and the connection goes on where it is. */
    @Test
    fun aDirectionThatComesBackInTimeKeepsThePath() =
        standbyRun { run ->
            val pushing = run.pushing(this)
            run.pair.runFor(5.seconds)
            run.pair.defaultMute = true
            run.pair.runFor(5.seconds)
            run.pair.defaultMute = false
            run.pair.runFor(20.seconds)
            pushing.cancel()
            assertEquals(0, run.pinned + run.unpinned)
        }

    /** Nowhere else to go: a fresh port is asked on the same network, and once the direction works again the path answers. */
    @Test
    fun withNoOtherNetworkAFreshPortIsTriedAndThePathAnswersOnceItWorks() =
        standbyRun(attached = false) { run ->
            val pushing = run.pushing(this)
            run.pair.runFor(5.seconds)
            run.pair.defaultMute = true
            run.pair.runUntil(within = 12.seconds) { run.unpinned > 0 }
            assertIs<PathNews.Silent>(run.news(), "what comes made a path that carries nothing of ours answer")
            run.pair.defaultMute = false
            run.pair.runFor(5.seconds)
            pushing.cancel()
            assertIs<PathNews.Answering>(run.news())
        }

    /** The same traffic for a minute with both directions working: never silent. */
    @Test
    fun aNetworkThatWorksBothWaysIsNeverLeft() =
        standbyRun { run ->
            val pushing = run.pushing(this)
            run.pair.runFor(60.seconds)
            run.stopEcho()
            pushing.cancel()
            run.pair.runFor(20.seconds)
            assertEquals(
                0L,
                run.pair.client.parts.news
                    .told()
                    .silences,
            )
        }

    private fun StandbyRun.news(): PathNews =
        pair.client.parts.news
            .read()

    /** The server writes on a stream of its own every [PUSH_EVERY]. */
    private fun StandbyRun.pushing(scope: CoroutineScope): Job =
        scope.launch {
            val stream = served.await().openStream()
            while (true) {
                stream.writeAvailableAndFree(line(), 1.seconds)
                pair.feedTimer.until(pair.feedTimer.now() + PUSH_EVERY.inWholeNanoseconds)
            }
        }

    private fun line(): PlatformBuffer =
        BufferPool.io.allocate(LINE.bytes).apply {
            repeat(LINE) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val LINE = 11
        const val NANOS_PER_MILLI = 1_000_000L
        val PUSH_EVERY = 200.milliseconds
    }
}
