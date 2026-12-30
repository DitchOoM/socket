@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/** A value too large for a run is encoded on a worker. A writer cancelled as that worker is done never gets it, and it goes back. */
class CancelledAsALargeValueIsEncodedTests {
    private object Takes : WriteRoute {
        @OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
        override val clock: Clock = VirtualClock()

        override suspend fun writeGroup(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) {
            for (bytes in buffers) write(bytes, deadline)
        }

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) = Unit
    }

    /** A value of [SIZE] bytes that runs [encoded] when it is written. */
    private class Large(
        private val encoded: () -> Unit,
    ) : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(SIZE.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            repeat(SIZE) { buffer.writeByte(value.toByte()) }
            encoded()
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = throw UnsupportedOperationException()
    }

    /** What the shared pool has handed out and not got back: its largest size so far less what is idle now. */
    private fun outstanding(): Int = BufferPool.io.stats().let { it.peakPoolSize - it.currentPoolSize }

    private suspend fun TestScope.writes(encoded: (Job) -> Unit) {
        val sends =
            ChunkedSends(
                Takes,
                ThrownFailures { LinkFailures.weClosed },
                { BufferFactory.managed() },
                worker = StandardTestDispatcher(testScheduler),
            )
        val out =
            object : ByteOut {
                override val writePolicy: Deadline = Deadline.UntilClosed
                override val scopedSends: ScopedSends = sends
            }
        lateinit var writer: Job
        writer = launch(start = CoroutineStart.LAZY) { out.write(1, Large { encoded(writer) }).fold({ }, { }) }
        writer.join()
        sends.close()
    }

    @Test
    fun theEncodedValueGoesBack() =
        runTest {
            writes { }
            val before = outstanding()
            repeat(WRITES) { writes { it.cancel() } }
            assertEquals(before, outstanding(), "runs of the shared pool that nobody gave back after $WRITES writes")
        }

    private companion object {
        const val SIZE = 64 * 1024
        const val WRITES = 8
    }
}
