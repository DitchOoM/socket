package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.core.testing.LoopScheduling
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * The time quiche's pacer gives each datagram is on the clock the loop reads: a datagram is due a pacing interval from now,
 * never a different clock's reading, which the connection would wait on or ignore.
 */
class CorePacingClockTests {
    /**
     * libquiche stamps a datagram's due time on the platform's monotonic clock, as the process reads it (`System.nanoTime` here).
     * The loop's clock is compared with those stamps, so it reads that same clock: counted from any other origin, every due
     * time looks hours ahead, which the pacer takes for another clock's reading and sends at once.
     */
    @Test
    fun theLoopsClockReadsTheClockLibquicheStampsDueTimesOn() {
        val before = System.nanoTime()
        val read = MonotonicClock.now().value
        val after = System.nanoTime()
        assertTrue(read in before..after, "the loop's clock read $read ns, the platform's monotonic clock read $before..$after ns")
    }

    @Test
    fun pacerTimesOfARealTransferAreOnTheLoopsClock() =
        recordedBlocking {
            skipOnMissingNativeLib(CorePacingClockTests::class) {
                val api = RecordingApi(loadQuicheApi())
                val scheduled = LoopScheduling.snapshot()
                // The client's own pacer times: the core server is step 4, and every sent datagram is timed alike.
                withEchoServer(realClock) { port ->
                    val client = connectCore(realClock, port, api = api, loops = realClock.loops)
                    val stream = client.connection.openStream()
                    var received = 0L
                    coroutineScope {
                        launch {
                            val chunk = BufferFactory.Default.allocate(CHUNK.bytes).apply { repeat(CHUNK) { writeByte(it.toByte()) } }
                            repeat(TOTAL / CHUNK) {
                                chunk.position(0)
                                chunk.setLimit(CHUNK)
                                stream.writeFully(chunk, 30.seconds)
                            }
                        }
                        while (received < TOTAL) {
                            val result = stream.read(30.seconds)
                            val resultBytes = result.bufferOrNull() ?: fail("the echo ended after $received of $TOTAL bytes: $result")
                            received += resultBytes.remaining()
                            resultBytes.freeIfNeeded()
                        }
                    }
                    client.connection.close(QuicError.NoError)
                    assertEquals(0L, client.conn.counts.pacingClockMismatches, "no datagram's due time was on another clock")
                }
                println(
                    "[pacing clock] ${api.reads.get()} datagrams; earliest ${api.earliest.get() / 1_000} us, latest ${api.latest.get() / 1_000} us from now",
                )
                assertTrue(api.reads.get() > 1_000, "a transfer of ${TOTAL / 1_048_576} MiB writes more datagrams than that")
                assertTrue(api.earliest.get() > -5_000_000_000L, "a due time is not in the far past: ${api.earliest.get()} ns")
                // A pacer schedules a flight at the pace of one round trip, so how far ahead a datagram may be due scales with the
                // largest round trip the connection measured; a clock of another origin or unit is off by hours or by a thousand-fold.
                val bound = 1_000_000_000L + 2 * api.largestRttNanos.get()
                assertTrue(
                    api.latest.get() < bound,
                    "a due time is within a second plus two round trips of now: ${api.latest.get()} ns, largest round trip " +
                        "${api.largestRttNanos.get()} ns; scheduling ${LoopScheduling.since(scheduled)}",
                )
            }
        }

    /** Remembers the earliest and the latest due time seen, relative to the clock at the moment it was read, and the largest round trip. */
    private class RecordingApi(
        private val real: QuicheApi,
    ) : QuicheApi by real {
        val reads = AtomicLong()
        val earliest = AtomicLong(Long.MAX_VALUE)
        val latest = AtomicLong(Long.MIN_VALUE)
        val largestRttNanos = AtomicLong()

        override fun connSend(
            conn: QuicheConn,
            buf: Long,
            bufLen: Int,
            sendInfo: QuicheSendInfo,
        ): Int {
            real.connPathStats(conn, 0)?.let { largestRttNanos.accumulateAndGet(it.rtt.inWholeNanoseconds, ::maxOf) }
            return real.connSend(conn, buf, bufLen, sendInfo)
        }

        override fun sendInfoAtNanos(info: QuicheSendInfo): Long {
            val due = real.sendInfoAtNanos(info)
            val fromNow = due - System.nanoTime()
            reads.incrementAndGet()
            earliest.accumulateAndGet(fromNow, ::minOf)
            latest.accumulateAndGet(fromNow, ::maxOf)
            return due
        }
    }

    private companion object {
        const val TOTAL = 16 * 1024 * 1024
        const val CHUNK = 65_536
    }
}
