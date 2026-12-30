package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicPathUse
import com.ditchoom.quic.QuicRoundTrip
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.core.conn.ArmedDeadline
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.FlightTail
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.conn.QuicheWait
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.observe.CountsSeen
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.testkit.flight.holdingALoopOnPurpose
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** Statistics and stall reports read from a core connection, on request only. */
class CoreObservationTests {
    @Test
    fun statsCountTheEchoAndMeasureTheActivePathAndAnEndedConnectionSaysSo() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreObservationTests::class) {
                CoreQuicAllocationTests().withClosingEchoServer { port ->
                    val client = connectCore(realClock, port, factory = leakedMemory(), loops = realClock.loops)
                    val stream = client.connection.openStream()
                    val payload = BufferFactory.Default.allocate(PAYLOAD.bytes).apply { repeat(PAYLOAD) { writeByte(1) } }
                    payload.resetForRead()
                    stream.writeAvailable(payload, 10.seconds)
                    val back = stream.read(10.seconds)
                    val backBytes = back.bufferOrNull() ?: fail("no echo: $back")
                    backBytes.freeIfNeeded()

                    val stats = assertIs<QuicStatsRead.Read>(client.connection.stats()).stats
                    assertTrue(stats.packetsSent > 0 && stats.packetsReceived > 0, "$stats")
                    assertTrue(stats.bytesSent >= PAYLOAD && stats.bytesReceived >= PAYLOAD, "$stats")
                    val path = stats.paths.single()
                    assertEquals(QuicPathUse.Carries, path.use)
                    assertEquals(client.connection.remoteAddress, path.ends.remote)
                    val roundTrip = assertIs<QuicRoundTrip.Measured>(path.roundTrip)
                    assertTrue(roundTrip.smoothed > Duration.ZERO && roundTrip.shortest > Duration.ZERO, "$path")
                    assertTrue(path.congestionWindowBytes > ByteCount.ZERO && path.pathMtuBytes >= MIN_QUIC_MTU.bytes, "$path")

                    client.connection.close(QuicError.NoError)
                    assertEquals(QuicStatsRead.Ended, client.connection.stats())
                }
            }
        }

    @Test
    fun aConnectionHeldInsideReportsNoAnswerAndOnceFreeReportsWhatAParkedReadWaitsOn() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreObservationTests::class) {
                CoreQuicAllocationTests().withClosingEchoServer { port ->
                    val client = connectCore(realClock, port, factory = leakedMemory(), loops = realClock.loops)
                    val stream = client.connection.openStream()
                    val parked = async { runCatching { stream.read(30.seconds) } }

                    val hold = HoldInside()
                    val before = client.conn.counts.seen()
                    client.conn.submit(hold, CallerPlace.HandToLoop)
                    assertTrue(hold.entered.await(10, TimeUnit.SECONDS), "the hold never got inside")
                    val held = client.connection.stallReport(STALL_BOUND)
                    assertIs<Life.Open>(held.life)
                    assertEquals(STALL_BOUND, assertIs<InsideAnswer.NoAnswer>(held.inside).waited)
                    hold.release.countDown()

                    val report = client.connection.stallReport(10.seconds)
                    assertIs<Life.Open>(report.life)
                    // Each of the hold and the two reports reached the connection handed to the loop, or left for the
                    // thread inside when the loop was in it (it serves the parked read's acknowledgements on its own).
                    val handedOff = { c: CountsSeen -> c.handedToLoop + c.leftForHolder }
                    assertTrue(
                        handedOff(report.counts) - handedOff(before) >= HANDED_OFF,
                        "the hold and both reports were handed to the loop or left for the thread inside",
                    )
                    val view = assertIs<InsideAnswer.Answered>(report.inside).view
                    assertEquals(1, view.liveStreams)
                    assertEquals(0, view.opensWaiting)
                    assertIs<QuicheWait.Due>(view.quiche, "an established connection always has quiche's idle timer")
                    // A report that runs in the turn its own deadline started sees it spent: that turn re-arms it as it ends.
                    val armed =
                        withTimeoutOrNull(10.seconds) {
                            var seen = view.deadline
                            while (seen !is ArmedDeadline.Due) {
                                seen = assertIs<InsideAnswer.Answered>(client.connection.stallReport(10.seconds).inside).view.deadline
                            }
                            seen
                        }
                    assertIs<ArmedDeadline.Due>(armed, "the loop must hold a deadline for quiche's timer")
                    val tail = assertIs<FlightTail.Last>(view.flight)
                    assertTrue(tail.held > 0 && tail.ago >= Duration.ZERO, "flight tail $tail")
                    assertIs<QuicStatsRead.Read>(view.stats)

                    client.connection.close(QuicError.NoError)
                    parked.await()
                    assertIs<InsideAnswer.Ended>(client.connection.stallReport(10.seconds).inside)
                }
            }
        }

    private class HoldInside : ConnWork() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun run(inside: Inside) {
            entered.countDown()
            holdingALoopOnPurpose(
                "the connection is held inside on purpose, to see what an observer says of a held turn",
            ) { release.await() }
        }

        override fun gone(end: ConnEnd) = Unit
    }

    private companion object {
        const val PAYLOAD = 64
        const val MIN_QUIC_MTU = 1200L
        val STALL_BOUND = 200.milliseconds

        /** The hold and the two stall reports. */
        const val HANDED_OFF = 3L
    }
}
