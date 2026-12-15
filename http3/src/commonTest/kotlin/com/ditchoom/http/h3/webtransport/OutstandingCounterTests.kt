package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.http.h3.closeCapsule
import com.ditchoom.http.h3.countedPool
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
            val counted = countedPool()
            val running = runSession(counted = counted)
            for (byte in maxClose) running.peer.send(listOf(byte))
            running.end.await()
            assertEquals(0, counted.outstanding())
        }

    @Test
    fun aCloseThatArrivesAByteAtATimeIsHeldInOneBufferNotOneForEachByte() =
        recordedTest {
            val counted = countedPool()
            val running = runSession(counted = counted)
            // Everything but the last byte: the session holds all of it and waits.
            for (byte in maxClose.dropLast(1)) running.peer.send(listOf(byte))
            testScheduler.runCurrent()
            assertEquals(maxClose.size, running.peer.reads, "the session read every byte sent and waits for the last")
            assertEquals(1, counted.outstanding(), "pooled buffers held for ${maxClose.size - 1} bytes of one capsule")
            running.peer.send(maxClose.takeLast(1))
            assertEquals(WebTransportSessionEnd.ByPeer(closeOf(3u, "a".repeat(1024))), running.end.await())
            assertEquals(0, counted.outstanding())
        }

    @Test
    fun buffersAFullPoolDropsAreNotReadAsOut() =
        recordedTest {
            val counted = countedPool()
            val more = List(MORE_THAN_A_POOL_KEEPS) { counted.pool.allocate(16.bytes) }
            assertEquals(MORE_THAN_A_POOL_KEEPS, counted.outstanding())
            more.forEach { it.freeIfNeeded() }
            assertEquals(0, counted.outstanding())
            // the old formula's defect, kept as the reason this counter exists: it calls the buffers the full pool dropped leaked
            assertTrue(counted.pool.missesLessPooled() > 0, "the default pool dropped buffers the old formula reads as out")
        }

    @Test
    fun aBufferHeldBackIsExactlyOneOut() =
        recordedTest {
            val counted = countedPool()
            val running = runSession(counted = counted)
            val held = counted.pool.allocate(16.bytes)
            for (byte in maxClose) running.peer.send(listOf(byte))
            running.end.await()
            assertEquals(1, counted.outstanding())
            held.freeIfNeeded()
            assertEquals(0, counted.outstanding())
        }

    private fun closeOf(
        code: UInt,
        reason: String,
    ) = (WebTransportClose.of(code, reason) as WebTransportCloseOf.Made).close

    private companion object {
        /** The default pool keeps 64. */
        const val MORE_THAN_A_POOL_KEEPS = 80
    }
}
