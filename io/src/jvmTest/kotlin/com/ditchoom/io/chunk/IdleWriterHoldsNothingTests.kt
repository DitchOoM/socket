@file:OptIn(com.ditchoom.io.InternalIoApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A link's writer lives as long as its connection and uses its writes again: it holds nothing of a message that is over, and nothing of a
 * cancelled caller's once the message goes on from a copy. Told by what the collector can take, since a buffer of the heap is never freed.
 */
class IdleWriterHoldsNothingTests {
    /** A socket that takes what the test says, and remembers each copy the writer made weakly. */
    private class Socket : GatherSink {
        val made = ArrayList<WeakReference<PlatformBuffer>>()

        override val copies: BufferFactory =
            object : BufferFactory by BufferFactory.managed() {
                override fun allocate(
                    size: ByteCount,
                    byteOrder: ByteOrder,
                ): PlatformBuffer = BufferFactory.managed().allocate(size, byteOrder).also { made += WeakReference(it) }
            }

        override val cancelledCaller = CancelledCaller.WaitsForTheGather

        override fun gather(
            first: PendingWrite,
            count: Int,
        ) = Unit

        override fun abandoned(expired: Boolean) = Unit

        override fun takenCancelled() = error("no deadline here")
    }

    private val socket = Socket()
    private val writer = PackingWriter(socket) { cont, result -> cont.resumeWith(result) }

    private fun message(): PlatformBuffer =
        BufferFactory.managed().allocate(8.bytes).also {
            it.writeLong(1L)
            it.resetForRead()
        }

    private fun assertCollected(
        what: String,
        gone: List<WeakReference<PlatformBuffer>>,
    ) {
        assertTrue(gone.isNotEmpty(), "no $what was made")
        var rounds = 0
        while (gone.any { it.get() != null } && rounds++ < GC_ROUNDS) {
            System.gc()
            System.runFinalization()
        }
        assertTrue(gone.all { it.get() == null }, "the writer still holds $what")
    }

    /** Two bytes of a message of [buffers] are out, then its caller is cancelled: weak references to its buffers. */
    private fun TestScope.cancelledPartWay(buffers: Int): List<WeakReference<PlatformBuffer>> {
        val sent = List(buffers) { message() }
        val writing =
            launch(start = CoroutineStart.UNDISPATCHED) {
                val now = if (buffers == 1) writer.writeNow(sent[0]) else writer.writeGroupNow(sent)
                assertIs<NowWrite>(now).await()
            }
        assertTrue(writer.advance(2))
        writing.cancel()
        runCurrent()
        assertTrue(writer.sweepOwned())
        runCurrent()
        assertTrue(writing.isCompleted)
        return sent.map { WeakReference(it) }
    }

    private fun TestScope.holdsNothingAfterACancel(buffers: Int) {
        val callers = cancelledPartWay(buffers)
        assertCollected("a cancelled caller's memory beside its copy", callers)
        assertTrue(!writer.advance(buffers * 8L - 2))
        assertCollected("a copy of a message that is over", socket.made)
    }

    @Test
    fun afterACancelledWrite() = runTest { holdsNothingAfterACancel(buffers = 1) }

    @Test
    fun afterACancelledGroup() = runTest { holdsNothingAfterACancel(buffers = 3) }

    @Test
    fun afterAGroupThatWentWhole() =
        runTest {
            fun sent(): List<WeakReference<PlatformBuffer>> {
                val buffers: List<ReadBuffer> = List(3) { message() }
                val write = assertIs<NowWrite>(writer.writeGroupNow(buffers))
                assertTrue(!writer.advance(3 * 8L))
                assertSame(Unit, write.look())
                return buffers.map { WeakReference(it as PlatformBuffer) }
            }
            assertCollected("a message that is over", sent())
        }

    private companion object {
        const val GC_ROUNDS = 50
    }
}
