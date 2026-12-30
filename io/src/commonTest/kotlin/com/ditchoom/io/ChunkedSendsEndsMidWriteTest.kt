@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/**
 * A write that took its memory while the link was open and finishes after the link ended must not leave that memory in a pool
 * the link no longer has. The close lands inside the write's own build block: the exact order take, close, give back, with
 * nothing racing.
 */
class ChunkedSendsEndsMidWriteTest {
    /** The default factory's buffers, counting what is allocated and what is freed (a buffer's first free only). */
    private class CountingFactory : BufferFactory by BufferFactory.Default {
        val made = mutableListOf<Counted>()

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = Counted(BufferFactory.Default.allocate(size, byteOrder)).also { made.add(it) }

        val outstanding: Int get() = made.count { it.frees == 0 }

        class Counted(
            private val inner: PlatformBuffer,
        ) : PlatformBuffer by inner {
            var frees = 0

            override fun freeNativeMemory() {
                frees++
                inner.freeNativeMemory()
            }
        }
    }

    private object Sink : WriteRoute {
        @OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
        override val clock: Clock = VirtualClock()

        override fun now(bytes: ReadBuffer): Any = NotNow

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) = Unit

        override suspend fun writeGroup(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) = Unit
    }

    @Test
    fun aBuiltWriteThatTheLinkEndsDuringGivesItsMemoryToTheFactory() =
        runTest {
            val factory = CountingFactory()
            val sends = ChunkedSends(Sink, ThrownFailures { throw it }, { factory })
            val out =
                object : ByteOut {
                    override val writePolicy: Deadline = Deadline.UntilClosed
                    override val scopedSends: ScopedSends = sends
                }
            out
                .write {
                    writeByte(1)
                    sends.close()
                }.fold({ }, { error("$it") })
            assertEquals(0, factory.outstanding, "buffers the factory made and nobody freed")
        }

    @Test
    fun aBuiltWriteThatFailsToBuildAfterTheLinkEndedGivesItsMemoryToTheFactory() =
        runTest {
            val factory = CountingFactory()
            val sends = ChunkedSends(Sink, ThrownFailures { throw it }, { factory })
            val out =
                object : ByteOut {
                    override val writePolicy: Deadline = Deadline.UntilClosed
                    override val scopedSends: ScopedSends = sends
                }
            out
                .write {
                    writeByte(1)
                    sends.close()
                    error("the builder gave up")
                }.fold({ error("expected a failure") }, { })
            assertEquals(0, factory.outstanding, "buffers the factory made and nobody freed")
        }
}
