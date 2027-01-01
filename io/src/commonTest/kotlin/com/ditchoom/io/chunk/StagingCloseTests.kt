package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Staging over a plain factory keeps idle buffers in a pool of its own until the link ends; after that it keeps none.
 * A write built on a link that has ended (its caller learns that only when the write fails) must go back to the factory too.
 */
@OptIn(InternalIoApi::class)
class StagingCloseTests {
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

            /** Runs once, when the pool next asks for this buffer's size: in the middle of a count of what it keeps. */
            var whenMeasured: () -> Unit = {}

            override val capacity: Int
                get() {
                    val run = whenMeasured
                    whenMeasured = {}
                    run()
                    return inner.capacity
                }

            override fun freeNativeMemory() {
                frees++
                inner.freeNativeMemory()
            }
        }
    }

    @Test
    fun aWriteBuiltAfterTheLinkEndedGivesItsMemoryBackToTheFactory() {
        val factory = CountingFactory()
        val staging = Staging(factory)
        staging.close()
        val chain = staging.chain()
        chain.writeByte(1)
        chain.release()
        assertEquals(0, factory.outstanding, "buffers the factory made and nobody freed")
    }

    @Test
    fun aWriteBuiltWhileTheLinkIsOpenKeepsItsMemoryForTheNextAndTheEndFreesIt() {
        val factory = CountingFactory()
        val staging = Staging(factory)
        val chain = staging.chain()
        chain.writeByte(1)
        chain.release()
        assertEquals(1, factory.outstanding, "the pool keeps it for the next write")
        staging.close()
        assertEquals(0, factory.outstanding, "the end frees what the pool kept")
    }

    /**
     * The pool counts what it keeps and then frees that much. A buffer taken in the middle of the count (here by the count itself, in a
     * connection by another thread that empties the pool too) led the count off the list, and every buffer behind it stayed for good.
     */
    @Test
    fun aBufferTakenWhileTheEndCountsThePoolLeavesNoneBehind() {
        val factory = CountingFactory()
        val staging = Staging(factory)
        val taken = List(KEPT) { staging.take(1) }
        taken.forEach { staging.giveBack(it) }
        assertEquals(KEPT, factory.outstanding, "the pool keeps them")
        factory.made.last().whenMeasured = { staging.take(1).let { } }
        staging.close()
        assertEquals(1, factory.outstanding, "only the one that was taken is out")
    }

    /** A link that ended before any write of it took staging memory: the first write that comes late builds on memory that is not kept. */
    @Test
    fun aLinkThatEndedBeforeItsFirstWriteKeepsNoStagingMemory() {
        val factory = CountingFactory()
        val route = OutcomeWritesRoute()
        val sends = ChunkedSends(route, route, { factory })
        sends.close()
        val chain = sends.chain()
        chain.writeByte(1)
        chain.release()
        assertEquals(0, factory.outstanding, "buffers the factory made and nobody freed")
    }

    private companion object {
        const val KEPT = 8
    }
}

private class OutcomeWritesRoute :
    com.ditchoom.io.chunk.WriteRoute,
    com.ditchoom.io.ThrownFailures {
    @OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
    override val clock: com.ditchoom.sansio.Clock = VirtualClock()

    override suspend fun writeGroup(
        buffers: List<com.ditchoom.buffer.ReadBuffer>,
        deadline: kotlin.time.Duration,
    ) {
        for (bytes in buffers) write(bytes, deadline)
    }

    override suspend fun write(
        bytes: com.ditchoom.buffer.ReadBuffer,
        deadline: kotlin.time.Duration,
    ) = Unit

    override fun failure(thrown: Throwable): com.ditchoom.outcome.TransferFailed = throw thrown
}
