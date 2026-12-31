@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.Utf8Check
import com.ditchoom.buffer.Utf8Checked
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.pool.byteSegmentsOfRun
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.buffer.writeText
import com.ditchoom.io.message.Boundary
import com.ditchoom.sansio.LaneWake
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Reading a message's text takes a view of its bytes, and nobody frees that view: on bytes from a pool, a view that holds a share
 * of the run keeps the run out of the pool for good (on wasm, linear memory that never returns). Reading the text of a message
 * (whole or assembled from pieces) or of checked UTF-8 bytes leaves nothing of the pool out.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TextSharesTest {
    private val pool =
        BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 8, defaultBufferSize = 64.bytes, factory = BufferFactory.Default)

    private fun out(): Long = pool.stats().let { it.poolMisses - it.currentPoolSize }

    private fun piece(text: String): PlatformBuffer =
        pool.allocate(64.bytes).also {
            it.writeText(text)
            it.resetForRead()
        }

    private fun proofOf(text: String): Utf8Checked {
        val bytes = BufferFactory.Default.allocate(64.bytes)
        bytes.writeText(text)
        bytes.resetForRead()
        return (Utf8Checked.of(bytes, 0, bytes.remaining()) as Utf8Check.Valid).proof
    }

    /** A piece of the pool, kept as the lane keeps one: its handle, given back (its run too) when the inbox lets it go. */
    private fun kept(buffer: PlatformBuffer): Long = handleOf(byteSegmentsOfRun(buffer, RunRelease { buffer.freeNativeMemory() }))

    @Test
    fun theTextOfAMessageInOnePieceLeavesNothingOut() =
        runTest(UnconfinedTestDispatcher()) {
            val inbox = Inbox(4, 1L shl 20, pool, { }, 0L)
            inbox.offer(WsKind.Text, kept(piece("hello")), Boundary.End, LaneWake { }, proofOf("hello"))
            assertEquals("hello", inbox.receive { it.text() }.fold({ it }, { null }))
            inbox.discardAll()
            assertEquals(0L, out(), "reading a message's text left a run of the pool out")
        }

    @Test
    fun theTextOfAMessageAssembledFromPiecesLeavesNothingOut() =
        runTest(UnconfinedTestDispatcher()) {
            val inbox = Inbox(4, 1L shl 20, pool, { }, 0L)
            inbox.offer(WsKind.Text, kept(piece("hel")), Boundary.More, LaneWake { })
            inbox.offer(WsKind.Text, kept(piece("lo")), Boundary.End, LaneWake { }, proofOf("hello"))
            assertEquals("hello", inbox.receive { it.text() }.fold({ it }, { null }))
            inbox.discardAll()
            assertEquals(0L, out(), "reading an assembled message's text left a run of the pool out")
        }

    @Test
    fun theTextOfCheckedBytesLeavesNothingOut() {
        val buffer = piece("hello")
        val made = Utf8Bytes.check(buffer) as Utf8Made.Checked
        assertEquals("hello", made.utf8.text())
        buffer.freeNativeMemory()
        assertEquals(0L, out(), "reading checked bytes' text left a run of the pool out")
    }
}
