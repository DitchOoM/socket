package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.writeFully
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Facts, not a verdict: a Wi-Fi that still answers but loses a share of every datagram both ways, with a second network that is
 * clean and attached. What does the connection do today, with no signal from the system? Each test prints what it measured
 * (`[lossy-wifi]` lines): when the client first asked for its other network, when that network carried, and the goodput of a steady
 * 100 KB a second stream (5 KB every 50 ms) before the loss, while it lasted and after the move. The only assertion is that the connection is open
 * at the end: whether a move should begin earlier is a design question these numbers are for.
 */
class LossyWifiFactsTests {
    @Test
    fun aWifiLosingTenPercentOfEverythingBothWays() = lossy(0.10)

    @Test
    fun aWifiLosingThirtyPercentOfEverythingBothWays() = lossy(0.30)

    @Test
    fun aWifiLosingFiftyPercentOfEverythingBothWays() = lossy(0.50)

    private fun lossy(loss: Double) =
        // A server that gives a silent stream up would end the stream this measures, and its goodput with it.
        standbyRun(serverWaits = 1.hours) { run ->
            run.stopEcho()
            val pair = run.pair
            var echoed = 0L
            val streaming = streams(run, onEcho = { echoed += it })
            pair.runFor(BASELINE)
            val baseline = echoed
            val lossAt = pair.now()
            pair.defaultLoss = loss
            var askedAt = -1L
            var landedAt = -1L
            var windowStart = echoed
            val windows = ArrayList<Long>()
            for (second in 1..LOSSY_SECONDS) {
                pair.runFor(1.seconds)
                windows += echoed - windowStart
                windowStart = echoed
                if (askedAt < 0 && pair.pins.isNotEmpty()) askedAt = pair.now() - lossAt
                if (landedAt < 0 && run.carried.pin is com.ditchoom.quic.quiche.core.udp.SocketPin.Network) landedAt = pair.now() - lossAt
            }
            streaming.cancel()
            val perSecond = BYTES_PER_SECOND
            val before = baseline / BASELINE.inWholeSeconds
            val during =
                windows
                    .take(
                        (
                            (
                                if (landedAt <
                                    0
                                ) {
                                    LOSSY_SECONDS.toLong()
                                } else {
                                    millis(landedAt) / 1000
                                }
                            )
                        ).toInt().coerceAtLeast(1),
                    ).average()
            val last = windows.takeLast(WINDOW_AT_END).average()
            println(
                "[lossy-wifi] loss ${(loss * 100).toInt()}%: offered $perSecond B/s; goodput before $before B/s, " +
                    "while on the lossy Wi-Fi ${during.toLong()} B/s, last $WINDOW_AT_END s ${last.toLong()} B/s; " +
                    "other network asked after ${if (askedAt < 0) "never in $LOSSY_SECONDS s" else "${millis(askedAt)} ms"}, " +
                    "carrying after ${if (landedAt < 0) "never in $LOSSY_SECONDS s" else "${millis(landedAt)} ms"}; " +
                    "path stats ${pair.clientPaths().map { "lost=${it.lost} sent=${it.sent} rtt=${it.rtt.inWholeMilliseconds}ms" }}",
            )
            assertTrue(pair.client.connection.end() is EdgeEnd.Open, "the connection ended: ${pair.client.connection.end()}")
        }

    /** One stream written 5 KB every 50 ms, its echo counted by [onEcho]. */
    private fun CoroutineScope.streams(
        run: StandbyRun,
        onEcho: (Int) -> Unit,
    ): Job =
        launch {
            val stream =
                run.pair.client.connection
                    .openStream()
            launch {
                while (true) {
                    when (val read = stream.read(1.hours).bufferOrNull()) {
                        is ReadBuffer -> {
                            onEcho(read.remaining())
                            read.freeIfNeeded()
                        }
                        else -> break
                    }
                }
            }
            while (true) {
                val chunk = scenarioPayload(CHUNK)
                try {
                    stream.writeFully(chunk, 1.hours)
                } finally {
                    chunk.freeIfNeeded()
                }
                run.pair.feedTimer.until(run.pair.feedTimer.now() + EVERY.inWholeNanoseconds)
            }
        }

    private companion object {
        const val CHUNK = 5000
        val EVERY = 50.milliseconds
        const val BYTES_PER_SECOND = 100_000
        val BASELINE = 5.seconds
        const val LOSSY_SECONDS = 40
        const val WINDOW_AT_END = 5
    }
}
