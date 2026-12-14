package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.http.h3.CountedPool
import com.ditchoom.http.h3.closeCapsule
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.http.h3.runSession
import com.ditchoom.http.h3.utf8
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The leak counter the buffer-return tests read is exact with the library's default pool, and still sees a real leak. */
class OutstandingCounterTests {
    private val maxClose = dataFrame(closeCapsule(3, utf8("a".repeat(1024))))

    /** What the counter was before: the pool's misses less what rests in it, which a pool that drops a returned buffer reads as out. */
    private fun BufferPool.missesLessPooled(): Int = stats().let { (it.poolMisses - it.currentPoolSize).toInt() }

    @Test
    fun aMaximalCloseFedByteByByteLeavesNoBufferOut() =
        recordedTest {
            val counted = CountedPool()
            val running = runSession(counted = counted)
            for (byte in maxClose) running.peer.send(listOf(byte))
            running.end.await()
            assertEquals(0, counted.outstanding())
            // the old formula's defect, kept as the reason this counter exists: it calls the buffers the full pool dropped leaked
            assertTrue(counted.pool.missesLessPooled() > 0, "the default pool dropped buffers the old formula reads as out")
        }

    @Test
    fun aBufferHeldBackIsExactlyOneOut() =
        recordedTest {
            val counted = CountedPool()
            val running = runSession(counted = counted)
            val held = counted.pool.allocate(16.bytes)
            for (byte in maxClose) running.peer.send(listOf(byte))
            running.end.await()
            assertEquals(1, counted.outstanding())
            held.freeIfNeeded()
            assertEquals(0, counted.outstanding())
            counted.release()
            counted.release()
        }
}
