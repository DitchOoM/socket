@file:OptIn(InternalIoApi::class, EngineApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.benchmark

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.io.ByteIn
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.read
import com.ditchoom.sansio.EngineApi
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.time.Duration

/**
 * What a bounded read costs beyond the bytes: a read whose first look finds nothing and waits ([ChunkedReads]'s waiting
 * loop, which measures what is left of the deadline) against the same read with no bound. The link is in memory, so the
 * deadline arithmetic is all there is: the benchmark exists to show that reading the deadline from the clock a socket was
 * given costs what reading it from the machine's did.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class ReadDeadlineMeasure {
    /** `30s` is a bounded read, `infinite` the same read with no bound. */
    @Param("30s", "infinite")
    var deadline: String = "30s"

    private val bytes: PlatformBuffer = BufferFactory.Default.allocate(64.bytes)
    private lateinit var policy: Deadline
    private lateinit var link: ByteIn

    /** A source with nothing at its first look, then the same buffer at its wait. */
    private class Late(
        private val buffer: ReadBuffer,
    ) : ChunkReads {
        override fun now(): Any = NotNow

        override suspend fun next(deadline: Duration): Any {
            buffer.position(0)
            return buffer
        }

        override fun giveBack(bytes: ReadBuffer) = Unit

        // The stream's own bytes, reused for its next piece: a reader that keeps them copies them.
        override fun handOver(bytes: ReadBuffer): ByteSegments? = null
    }

    @Setup
    fun setUp() {
        bytes.resetForWrite()
        repeat(64) { bytes.writeByte(1) }
        bytes.resetForRead()
        policy = if (deadline == "infinite") Deadline.UntilClosed else Deadline.Within(DEADLINE)
        val reads = ChunkedReads(Late(bytes), clock = MonotonicClock)
        link =
            object : ByteIn {
                override val readPolicy: Deadline = policy
                override val scopedReads: ScopedReads = reads
            }
    }

    @Benchmark
    fun readThatWaits(): Int {
        val read: suspend () -> Int = {
            link
                .read(policy) {
                    val n = remaining
                    skip()
                    n
                }.fold({ it }, { error("$it") })
        }
        // Nothing here suspends: starting the coroutine in place measures the read, not a dispatcher.
        return read.startCoroutineUninterceptedOrReturn(Continuation(EmptyCoroutineContext) { }) as Int
    }
}

private val DEADLINE = Duration.parse("30s")
