@file:OptIn(InternalIoApi::class, EngineApi::class, InternalBufferApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.http.h3.TrackingBuffers
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.chunk.Leases
import com.ditchoom.sansio.EngineApi
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What [HeldContent] holds for its reader: how much, in how many chunks, and that all of it goes back to its memory. */
class HeldContentTest {
    private val memory = TrackingBuffers()

    /** A window of 256 KiB: 64 KiB may be unread, in chunks of 4 KiB. */
    private val held = HeldContent(memory, 256.KiB)

    /** The connection the content comes on, which goes on until a test ends it. */
    private val connection = Job()

    @AfterTest
    fun over() = memory.releaseAll()

    private var next = 0

    /** Takes [size] bytes, each one more than the byte before it. */
    private fun take(
        size: Int,
        into: HeldContent = held,
    ): ArrayDeque<ByteSegments> {
        val from = BufferFactory.Default.allocate(size.bytes)
        repeat(size) { from.writeByte(next++.toByte()) }
        from.resetForRead()
        val lease = Leases.lend(from, Leases.stripe())
        val pieces = ArrayDeque<ByteSegments>()
        try {
            val lent = Lent(lease)
            while (lent.remaining > 0) pieces.addLast(into.take(lent))
        } finally {
            Leases.end(lease)
            from.freeNativeMemory()
        }
        return pieces
    }

    private val liveBytes: Int get() = memory.live.sumOf { it.size }

    private fun ByteSegments.text(): List<Byte> {
        val all = ArrayList<Byte>()
        forEachRunInPlace { run -> while (run.remaining() > 0) all += run.readByte() }
        return all
    }

    private suspend fun fill(piece: Int): ArrayDeque<ByteSegments> {
        val unread = ArrayDeque<ByteSegments>()
        var waits = false
        kotlinx.coroutines.coroutineScope {
            val filling =
                launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    while (true) {
                        unread += take(piece)
                        waits = true
                        held.awaitRoom(connection)
                        waits = false
                    }
                }
            assertTrue(waits, "it stops")
            filling.cancel()
        }
        return unread
    }

    @Test
    fun thePiecesSayWhatWasLentWhateverTheirSizes() {
        val pieces = ArrayDeque<ByteSegments>()
        for (size in listOf(1, 700, 4096, 5000, 3, 128, 9000)) pieces += take(size)
        val got = pieces.flatMap { it.text() }
        assertEquals(List(next) { it.toByte() }, got)
        pieces.forEach { it.close() }
        held.close()
        assertEquals(emptyList(), memory.live, memory.describeLive())
        assertEquals(0, memory.freedTwice)
    }

    @Test
    fun onlySoMuchIsHeldUnreadWhateverThePiecesSizes() =
        recordedTest {
            for (piece in listOf(1, 700, 4096, 16_384)) {
                val unread = fill(piece)
                val live = liveBytes
                assertTrue(live <= 64 * 1024 + 16 * 1024 + 4096, "$live bytes for unread pieces of $piece")
                assertTrue(live >= 64 * 1024, "the whole bound is used: $live bytes for pieces of $piece")
                unread.forEach { it.close() }
            }
            held.close()
            assertEquals(emptyList(), memory.live, memory.describeLive())
        }

    @Test
    fun itGoesOnOnceHalfOfItWasRead() =
        recordedTest {
            val unread = fill(4096)
            assertEquals(16, unread.size)
            val waiting = async { held.awaitRoom(connection) }
            runCurrent()
            repeat(7) { unread.removeFirst().close() }
            runCurrent()
            assertFalse(waiting.isCompleted, "9 of 16 chunks are unread")
            unread.removeFirst().close()
            runCurrent()
            assertTrue(waiting.isCompleted)
            unread.forEach { it.close() }
            held.close()
        }

    /** A value that is in two pieces: its reader keeps the first until the second is there. */
    @Test
    fun aReaderThatKeepsOnePieceGetsTheNextWhateverTheWindow() =
        recordedTest {
            // A pool gives out more than it is asked for.
            val pooled =
                object : BufferFactory by memory {
                    override fun allocate(
                        size: ByteCount,
                        byteOrder: ByteOrder,
                    ) = memory.allocate(maxOf(size, 16.KiB), byteOrder)
                }
            val windows = listOf(1, 1024, 4096, 7168, 16_384, 65_536, 131_071, 131_072, 262_144, 1_048_576).map { it.bytes }
            for ((window, from) in windows.map { it to memory } + windows.map { it to pooled }) {
                val content = HeldContent(from, window)
                val kept = ArrayDeque<ByteSegments>()
                repeat(200) {
                    kept += take(300, content)
                    while (kept.size > 1) kept.removeFirst().close()
                    val waiting = async { content.awaitRoom(connection) }
                    runCurrent()
                    assertTrue(waiting.isCompleted, "a window of $window: nothing is read after piece ${it + 1} while that one is kept")
                }
                kept.forEach { it.close() }
                content.close()
            }
            assertEquals(emptyList(), memory.live, memory.describeLive())
        }

    @Test
    fun nobodyWaitsForRoomOnAConnectionThatIsOver() =
        recordedTest {
            val unread = fill(4096)
            val waiting = async { held.awaitRoom(connection) }
            runCurrent()
            assertFalse(waiting.isCompleted)
            connection.complete()
            runCurrent()
            assertTrue(waiting.isCompleted)
            held.awaitRoom(connection)
            unread.forEach { it.close() }
            held.close()
        }

    @Test
    fun aReaderThatKeepsUpUsesTheSameChunksAgain() {
        repeat(1000) { take(4096).forEach { it.close() } }
        assertTrue(memory.allocations <= 2, "${memory.allocations} chunks for a reader that reads each piece as it comes")
        held.close()
        assertEquals(emptyList(), memory.live, memory.describeLive())
    }

    @Test
    fun aPieceReadAfterTheEndGoesBackThen() {
        val late = take(10)
        held.close()
        assertEquals(1, memory.live.size)
        assertEquals(List(10) { it.toByte() }, late.first().text())
        late.first().close()
        assertEquals(emptyList(), memory.live, memory.describeLive())
        assertEquals(0, memory.freedTwice)
    }
}
