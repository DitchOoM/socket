@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A message has one buffer more than a gather takes. Its caller is cancelled while the first gather is under way, so the last buffer goes
 * on from a copy, and the link sends that buffer while the caller makes the copy. The copy's memory comes from the sink's factory and the
 * link's turns run in there, so the order is the test's on every platform. The orders around it are [GroupLeavesLincheckTest]'s.
 */
class GroupLeavesAsItIsSentTests {
    /** What the link does while the caller asks for its copy's memory: once. */
    private var meanwhile: () -> Unit = {}
    private val wire = StringBuilder()
    private val gathers = ArrayDeque<List<PendingWrite>>()

    private val sink =
        object : GatherSink {
            override fun gather(
                first: PendingWrite,
                count: Int,
            ) {
                val members = ArrayList<PendingWrite>()
                var next: PendingWrite? = first
                repeat(count) {
                    members += next!!
                    next = next!!.nextInBatch
                }
                gathers.addLast(members)
            }

            override fun takenCancelled() = Unit

            override val cancelledCaller get() = CancelledCaller.Leaves

            override val copies: BufferFactory =
                object : BufferFactory by BufferFactory.managed() {
                    override fun allocate(
                        size: ByteCount,
                        byteOrder: ByteOrder,
                    ): PlatformBuffer {
                        meanwhile.also { meanwhile = {} }()
                        return BufferFactory.managed().allocate(size, byteOrder)
                    }
                }
        }

    private val writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }

    private fun octet(value: Char): PlatformBuffer =
        BufferFactory.managed().allocate(1.bytes).also {
            it.writeByte(value.code.toByte())
            it.resetForRead()
        }

    /** The link copies the gather in flight and has written all of it. */
    private fun sends() {
        val gather = gathers.removeFirst()
        var bytes = 0L
        for (write in gather) {
            for (i in 0 until write.unsent) wire.append(write.buffer[write.unsentFrom + i].toInt().toChar())
            bytes += write.unsent
        }
        writer.gatherCopied()
        writer.gatherDone(bytes)
    }

    @Test
    fun theCallerHearsOfItsCancellationAndNothingElse() {
        val message = List(PackingWriter.MAX_BATCH + 1) { octet(if (it < PackingWriter.MAX_BATCH) 'a' else 'b') }
        val ends = ArrayList<Throwable?>()
        val writes =
            CoroutineScope(Job() + Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    writer.writeGroup(message)
                    ends += null
                } catch (thrown: Throwable) {
                    ends += thrown
                }
            }
        var turns = 0
        meanwhile = {
            sends()
            sends()
            turns++
        }
        writes.cancel()
        assertEquals(1, turns, "the link had its turns while the copy was made")
        assertEquals("a".repeat(PackingWriter.MAX_BATCH) + "b", wire.toString())
        assertIs<CancellationException>(ends.single())
        assertEquals(0, gathers.size)
    }
}
