package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.delay
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The retained-memory row "after a burst, then quiet": a burst of short streams leaves idle read buffers resting in the loops' banks, and
 * after two idle periods (the sweep marks them, then frees them) no loop of the process keeps one. Real loops, real time (about 12 s).
 */
class IdleBankQuietTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aBurstOfStreamsLeavesBuffersAndTwoQuietPeriodsTakeThemAll() {
        var afterBurst = -1
        var afterQuiet = -1
        recordedBlocking {
            skipOnMissingNativeLib(IdleBankQuietTests::class) {
                withCoreServer(onConnection = { connection ->
                    connection.handleStreams { stream ->
                        // Reads until the stream ends: the last read ends with its buffer unused, which the connection keeps in its loop's bank.
                        while (stream.read(10.seconds) { } is ScopedReadResult.Data<*>) Unit
                        stream.close()
                    }
                }) { server ->
                    val client = connectCore(server.port, loops = loops, factory = BufferPool.io)
                    val payload = BufferPool.io.allocate(1.bytes).apply { writeByte(1) }
                    repeat(BURST) {
                        val stream = client.connection.openStream()
                        payload.position(0)
                        stream.writeAvailable(payload, 10.seconds)
                        stream.close()
                    }
                    delay(1.seconds)
                    afterBurst = server.loop.idleResting() + loops.idleBanks().sumOf { it.resting() }
                    // Two periods and a little: the first sweep marks what rests, the second frees it.
                    delay((2 * IdleReadBank.IDLE_PERIOD_NANOS / 1_000_000_000L + 2).seconds)
                    afterQuiet = server.loop.idleResting() + loops.idleBanks().sumOf { it.resting() }
                    client.connection.close(QuicError.NoError)
                }
            }
        }
        println("[idle bank] after a burst of $BURST streams: $afterBurst buffers rest; after two quiet periods: $afterQuiet")
        assertTrue(afterBurst > 0, "a burst of streams leaves buffers in the banks (else this proves nothing)")
        assertEquals(0, afterQuiet, "two quiet periods give back every resting buffer")
    }

    private companion object {
        const val BURST = 100
    }
}
