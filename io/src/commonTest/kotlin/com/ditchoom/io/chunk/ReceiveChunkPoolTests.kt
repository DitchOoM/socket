@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.SegmentsGone
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Counts each chunk's allocation and frees (by identity), and refuses a free of memory a test still marks as lent. */
internal class CountingChunkMemory : ChunkMemory {
    val allocated = mutableListOf<PlatformBuffer>()
    private val freed = mutableListOf<PlatformBuffer>()
    val lent = IdentitySet()

    override fun allocate(size: Int): PlatformBuffer = BufferFactory.managed().allocate(size.bytes).also { allocated += it }

    override fun free(buffer: PlatformBuffer) {
        check(buffer !in lent) { "freed while lent" }
        freed += buffer
    }

    fun frees(buffer: PlatformBuffer): Int = freed.count { it === buffer }

    val totalFrees: Int get() = freed.size

    fun assertEachFreedOnce() = allocated.forEach { assertEquals(1, frees(it), "frees of one chunk") }
}

/** Buffers compare by content; the pool's bookkeeping is by identity. */
internal class IdentitySet {
    private val items = mutableListOf<Any>()

    operator fun contains(x: Any): Boolean = items.any { it === x }

    operator fun plusAssign(x: Any) {
        if (x !in this) items += x
    }

    operator fun minusAssign(x: Any) {
        items.removeAll { it === x }
    }
}

@OptIn(ExperimentalSansIoApi::class)
class ReceiveChunkPoolTests {
    private val memory = CountingChunkMemory()
    private val pool = ReceiveChunkPool(chunkSize = 64, capacity = 2, memory = memory)

    private fun take(): ReceiveChunk =
        pool.acquire({ it.also { c -> memory.lent += c.buffer } }, { error("exhausted") }, { error("closed") })

    private fun outcome(): String = pool.acquire({ "lent ${it.index}" }, { "exhausted" }, { "closed" })

    private fun ReceiveChunk.letGo() {
        memory.lent -= buffer
        release()
    }

    @Test
    fun chunksAreCreatedOnceThenReused() {
        val a = take()
        val b = take()
        assertEquals("exhausted", outcome())
        a.letGo()
        val again = take()
        assertSame(a, again)
        assertEquals(2, memory.allocated.size)
        assertEquals(2, pool.alive)
        again.letGo()
        b.letGo()
    }

    @Test
    fun aLentChunkIsClearedForWriting() {
        val a = take()
        a.buffer.writeInt(7)
        a.buffer.resetForRead()
        a.letGo()
        val again = take()
        assertEquals(0, again.buffer.position())
        assertEquals(64, again.buffer.limit())
        again.letGo()
    }

    @Test
    fun aKeptSliceHoldsItsChunkUntilReleased() {
        val a = take()
        repeat(8) { a.buffer.writeByte(it.toByte()) }
        val kept = a.keep(offset = 2, length = 3)
        a.release() // the link let go; the slice still holds it
        assertEquals("lent 1", outcome()) // chunk 0 is not back
        assertEquals(3L, kept.size.inWholeBytes)
        kept.forEachRunInPlace { assertEquals(2.toByte(), it.readByte()) }
        memory.lent -= a.buffer
        kept.close()
        assertEquals("lent 0", outcome())
    }

    /** A socket asks a buffer for the memory under it: one it cannot see through is copied before it is sent. */
    @Test
    fun aKeptSliceLeadsToTheChunksOwnMemoryAtItsOwnBytes() {
        val a = take()
        repeat(8) { a.buffer.writeByte(it.toByte()) }
        val kept = a.keep(offset = 2, length = 3)
        kept.forEachRunInPlace { run ->
            val under = run.unwrapFully()
            assertFalse(under is BufferWrapper || under === run, "the slice is opaque: $under")
            assertEquals(2, under.position())
            assertEquals(5, under.limit())
            // What reads the memory moves the slice with it, as a write to a channel does.
            assertEquals(2.toByte(), under.readByte())
            assertEquals(3, run.position())
        }
        kept.close()
        a.letGo()
    }

    @Test
    fun aReleasedSliceDoesNotLeadToTheMemoryItGaveBack() {
        val a = take()
        val kept = a.keep(0, 4)
        lateinit var run: ReadBuffer
        kept.forEachRunInPlace { run = it }
        kept.close()
        assertFailsWith<HeldAfterRelease> { run.unwrapFully() }
        a.letGo()
    }

    @Test
    fun aReleasedSliceIsReusedByTheNextKeep() {
        val a = take()
        val first = a.keep(0, 4)
        var firstRun: ReadBuffer? = null
        first.forEachRunInPlace { firstRun = it }
        first.close()
        val second = a.keep(4, 4)
        // The same pooled slice backs the second keep's run: nothing was allocated for it.
        second.forEachRunInPlace {
            assertSame(firstRun, it)
            assertEquals(4, it.position())
        }
        second.close()
        a.letGo()
    }

    @Test
    fun closeFreesFreeChunksAtOnceAndLentOnesAtTheirLastRelease() {
        val a = take()
        val b = take()
        b.letGo()
        val kept = a.keep(0, 1)
        a.release()
        pool.close()
        assertEquals(1, memory.totalFrees) // b only
        assertEquals("closed", outcome())
        memory.lent -= a.buffer
        kept.close()
        memory.assertEachFreedOnce()
        assertEquals(0, pool.alive)
    }

    @Test
    fun releaseThenCloseFreesOnce() {
        val a = take()
        a.letGo()
        pool.close()
        pool.close()
        memory.assertEachFreedOnce()
    }

    @Test
    fun aSecondReleaseIsTheHoldersBug() {
        val a = take()
        a.letGo()
        assertFailsWith<ReleasedTwice> { a.release() }
        val b = take()
        val kept = b.keep(0, 1)
        kept.close()
        // ByteSegments: a second close of the same handle does nothing; any other use of it is refused.
        kept.close()
        assertFailsWith<SegmentsGone> { kept.size }
        b.letGo()
    }

    @Test
    fun noHolderCanBeAddedToAChunkNobodyHolds() {
        val a = take()
        a.letGo()
        assertFailsWith<HeldAfterRelease> { a.retain() }
        assertFailsWith<HeldAfterRelease> { a.keep(0, 1) }
    }

    @Test
    fun retainedMemoryIsBoundedByCapacity() {
        val chunks = List(2) { take() }
        repeat(10) { assertEquals("exhausted", outcome()) }
        chunks.forEach { it.letGo() }
        assertTrue(memory.allocated.size <= pool.capacity)
    }

    @Test
    fun aSliceKeptWithACreditAddsItsLengthOnReleaseAndWakesTheLaneOnce() {
        val a = take()
        val credit = Credit()
        var wakes = 0
        val wake = LaneWake { wakes++ }
        val kept = a.keep(2, 5, credit, wake)
        assertEquals(0, wakes, "nothing until the holder lets go")
        kept.close()
        assertEquals(1, wakes)
        kept.close()
        assertEquals(1, wakes, "a second close of the same segments does nothing: it credits nothing")
        assertFailsWith<SegmentsGone> { kept.size }
        assertEquals(5L.bytes, credit.take())
        a.letGo()
    }

    @Test
    fun aReusedSliceCreditsItsNewFlowNeverTheOneBefore() {
        val a = take()
        val first = Credit()
        val second = Credit()
        val wake = LaneWake { }
        val kept = a.keep(0, 4, first, wake)
        var keptRun: ReadBuffer? = null
        kept.forEachRunInPlace { keptRun = it }
        kept.close()
        val again = a.keep(4, 6, second, wake)
        again.forEachRunInPlace { assertSame(keptRun, it, "the released slice is the spare the next keep takes") }
        again.close()
        assertEquals(4L.bytes, first.take())
        assertEquals(6L.bytes, second.take())
        a.letGo()
    }
}
