@file:OptIn(InternalIoApi::class, EngineApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Portion
import com.ditchoom.sansio.EngineApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A gather's owner that has no memory for the copy of a message ends that link and no other: it throws nothing at whoever drives it (a loop
 * with other links on it), the message's writer hears why, and the memory's owner has it back, as nobody reads it any more.
 */
class CopyRunsOutTests {
    private class NoMemory : RuntimeException("no memory for a copy")

    @Test
    fun theLinkEndsAndItsDriverGoesOn() =
        runTest {
            // Not the test's own: a writer that nobody answers waits for ever, and the test would wait for it.
            val callers = CoroutineScope(Dispatchers.Unconfined + Job())
            var ended = 0
            val sink =
                object : GatherSink {
                    override fun gather(
                        first: PendingWrite,
                        count: Int,
                    ) = Unit

                    override fun takenCancelled() {
                        ended++
                    }

                    override fun abandoned(expired: Boolean) = Unit

                    override val cancelledCaller get() = CancelledCaller.WaitsForTheGather

                    override val copies: BufferFactory =
                        object : BufferFactory by BufferFactory.managed() {
                            override fun allocate(
                                size: ByteCount,
                                byteOrder: ByteOrder,
                            ): PlatformBuffer = throw NoMemory()
                        }
                }
            val writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }
            val portion =
                Portion().also {
                    it.cut.add(BufferFactory.managed().allocate(4.bytes).also { b -> b.setLimit(4) })
                    it.size = 4
                }
            val writing = callers.async(start = CoroutineStart.UNDISPATCHED) { runCatching { writer.writePortion(portion) } }
            val wanted = callers.launch(start = CoroutineStart.UNDISPATCHED) { portion.letGo() }
            assertFalse(wanted.isCompleted, "the gather still reads it")
            assertFalse(writer.sweepOwned(), "nothing of this link is owed")
            assertTrue(writing.isCompleted, "the writer hears of it")
            assertIs<NoMemory>(writing.await().exceptionOrNull())
            assertTrue(wanted.isCompleted, "the memory is its owner's")
            assertTrue(!writer.abandonedPending)
            assertEquals(1, ended, "the link was ended")
        }
}
