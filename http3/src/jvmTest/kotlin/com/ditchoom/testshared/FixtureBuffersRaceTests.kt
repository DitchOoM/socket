package com.ditchoom.testshared

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The fixture record is touched from the test thread (releaseAll) and from the threads of the code under test (allocate, and
 * free by the code under test). A full :http3:jvmTest once failed hundreds of tests with NullPointerException and
 * NoSuchElementException out of releaseAll: an unsynchronised HashSet. The interleaving is forced here with latches: one
 * thread is inside releaseAll, held at the first free; a second thread allocates and frees meanwhile.
 */
@OptIn(InternalBufferApi::class)
class FixtureBuffersRaceTests {
    private class Spy(
        val onFree: (Int) -> Unit,
    ) : BufferFactory {
        val freedCount = AtomicInteger()
        private val ids = AtomicInteger()

        override val allocatesNativeMemory: Boolean get() = BufferFactory.Default.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            val id = ids.getAndIncrement()
            val real = BufferFactory.Default.allocate(size, byteOrder)
            return object : PlatformBuffer by real, CloseableBuffer {
                override val isFreed: Boolean get() = false

                override fun freeNativeMemory() {
                    freedCount.incrementAndGet()
                    onFree(id)
                    real.freeNativeMemory()
                }
            }
        }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = BufferFactory.Default.wrap(array, byteOrder)
    }

    @Test
    fun aBufferAllocatedWhileReleaseAllRunsIsStillGivenBackByTheNextReleaseAll() {
        val insideFree = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val spy =
            Spy { id ->
                if (id == 0) {
                    insideFree.countDown()
                    assertTrue(resume.await(10, TimeUnit.SECONDS))
                }
            }
        val fixtures = TrackedBufferFactory(spy)
        fixtures.allocate(ByteCount(8))
        val releasing = thread { fixtures.releaseAll() }
        assertTrue(insideFree.await(10, TimeUnit.SECONDS))
        // releaseAll is parked at its first free; a worker of the code under test allocates now.
        fixtures.allocate(ByteCount(8))
        resume.countDown()
        releasing.join(10_000)
        fixtures.releaseAll()
        assertEquals(2, spy.freedCount.get(), "the buffer allocated during releaseAll was dropped, never given back")
    }

    @Test
    fun aBufferFreedByTheCodeUnderTestWhileReleaseAllRunsIsFreedOnce() {
        val insideFree = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val spy =
            Spy { id ->
                if (id == 0) {
                    insideFree.countDown()
                    assertTrue(resume.await(10, TimeUnit.SECONDS))
                }
            }
        val fixtures = TrackedBufferFactory(spy)
        fixtures.allocate(ByteCount(8))
        val second = fixtures.allocate(ByteCount(8)) as CloseableBuffer
        val releasing = thread { fixtures.releaseAll() }
        assertTrue(insideFree.await(10, TimeUnit.SECONDS))
        second.freeNativeMemory()
        resume.countDown()
        releasing.join(10_000)
        fixtures.releaseAll()
        assertEquals(2, spy.freedCount.get(), "each buffer is given back exactly once")
    }
}
