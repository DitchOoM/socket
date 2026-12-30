package com.ditchoom.quic.quiche.core.edge

import android.os.Debug
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeText
import com.ditchoom.io.writeFully
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Measurement)

/**
 * ART's native heap stays flat across thousands of stream reads on a real core client and echo server: the device-side
 * member of the JVM soak, which measures the resident set. A device's resident set is not usable for this, so the number
 * is [Debug.getNativeHeapAllocatedSize], after a collection and a drain of the finalizer threads. A read whose buffer is
 * never released leaks about 128 kB per round trip across the two in-process peers: [READS] reads leak about 190 MB
 * against a bound of 24 MB.
 */
@RunWith(AndroidJUnit4::class)
class AndroidCoreStreamReadMemorySoakTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(5.minutes) as IdleTimeout.After.Made.Ok).timeout)

    @After
    fun closeLoops() = loops.close()

    @Test
    fun theNativeHeapIsFlatAcrossThousandsOfScopedStreamReads() =
        recordedBlocking {
            withTimeout(SOAK_BUDGET) {
                withCoreEchoServer(realClock, options = options.forServer()) { server ->
                    val client = connectCore(realClock, server.port, loops = loops, options = options)
                    val stream = client.connection.openStream()
                    val out = BufferPool.io.allocate(PAYLOAD.length.bytes)
                    try {
                        repeat(WARMUP_READS) { stream.echoRound(out) }
                        val before = settledNativeHeap()

                        var echoed = 0L
                        repeat(READS) { echoed += stream.echoRound(out) }

                        val after = settledNativeHeap()
                        assertEquals(READS.toLong() * PAYLOAD.length, echoed, "the soak did not echo what it sent")
                        val growth = after - before
                        assertTrue(
                            growth <= MAX_GROWTH_BYTES,
                            "ART's native heap grew across $READS stream reads: a read buffer is not released. " +
                                "${before}B -> ${after}B (+${growth}B, ${growth / READS}B/read), bound=${MAX_GROWTH_BYTES}B",
                        )
                    } finally {
                        out.freeIfNeeded()
                        stream.close()
                        client.connection.close(QuicError.NoError)
                    }
                }
            }
        }

    /** Collects, lets ART's finalizer and reference threads drain, then reads the native heap. */
    private fun settledNativeHeap(): Long {
        repeat(3) {
            Runtime.getRuntime().gc()
            System.runFinalization()
            Thread.sleep(SETTLE_MILLIS)
        }
        return Debug.getNativeHeapAllocatedSize()
    }

    /** One lock-step round trip; loops until the whole payload is back, so a split read cannot desync. */
    private suspend fun QuicByteStream.echoRound(out: PlatformBuffer): Int {
        out.resetForWrite()
        out.writeText(PAYLOAD)
        out.resetForRead()
        writeFully(out, OP_DEADLINE)
        var received = 0
        while (received < PAYLOAD.length) {
            when (val chunk = read(OP_DEADLINE) { it.remaining() }) {
                is ScopedReadResult.Data -> received += chunk.value
                ScopedReadResult.End -> error("the peer finished the stream mid-soak after $received bytes of this round")
                ScopedReadResult.Reset -> error("the peer reset the stream mid-soak after $received bytes of this round")
            }
        }
        return received
    }

    private companion object {
        const val PAYLOAD = "probe-538;"
        const val WARMUP_READS = 200
        const val READS = 1500
        const val MAX_GROWTH_BYTES = 24L * 1024L * 1024L
        const val SETTLE_MILLIS = 300L
        val OP_DEADLINE: Duration = 20.seconds
        val SOAK_BUDGET: Duration = 5.minutes
    }
}
