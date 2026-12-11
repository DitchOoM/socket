package com.ditchoom.transport.io

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Kept
import com.ditchoom.sansio.LaneWake
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
        assertEquals(3, kept.bytes.remaining())
        assertEquals(2.toByte(), kept.bytes.readByte())
        memory.lent -= a.buffer
        kept.release()
        assertEquals("lent 0", outcome())
    }

    @Test
    fun aReleasedSliceIsReusedByTheNextKeep() {
        val a = take()
        val first = a.keep(0, 4)
        first.release()
        val second = a.keep(4, 4)
        assertSame<Kept>(first, second)
        assertEquals(4, second.bytes.position())
        second.release()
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
        kept.release()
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
        kept.release()
        assertFailsWith<ReleasedTwice> { kept.release() }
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
        kept.release()
        assertEquals(1, wakes)
        assertFailsWith<ReleasedTwice> { kept.release() }
        assertEquals(1, wakes, "a second release is refused before it credits anything")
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
        kept.release()
        val again = a.keep(4, 6, second, wake)
        assertSame<Kept>(kept, again, "the released slice is the spare the next keep takes")
        again.release()
        assertEquals(4L.bytes, first.take())
        assertEquals(6L.bytes, second.take())
        a.letGo()
    }
}
