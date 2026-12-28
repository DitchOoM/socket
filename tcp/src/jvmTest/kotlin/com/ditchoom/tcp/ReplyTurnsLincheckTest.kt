package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * Replies from any thread, a socket that takes them, passes of the connection's thread and the end, over the real [ReplyTurns]: one at a time
 * is at the buffer, what was queued goes out once, and the memory goes back once, after the last one that has it.
 */
class ReplyTurnsLincheckTest {
    private val atTheBuffer = AtomicInteger()
    private val wrong = AtomicInteger()
    private val out = AtomicInteger()
    private val queued = AtomicInteger()
    private val sent = AtomicInteger()
    private val dropped = AtomicInteger()
    private val ended = AtomicBoolean()

    @Volatile
    private var loop: Thread? = null

    private val memory =
        object : BufferFactory by BufferFactory.managed() {
            override fun allocate(
                size: ByteCount,
                byteOrder: ByteOrder,
            ): PlatformBuffer {
                out.incrementAndGet()
                return Watched(BufferFactory.managed().allocate(size, byteOrder))
            }
        }

    private inner class Watched(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        CloseableBuffer,
        BufferWrapper {
        private val freed = AtomicBoolean()
        override val isFreed: Boolean get() = freed.get()

        override fun wrapped(): PlatformBuffer = inner

        override fun freeNativeMemory() {
            if (atTheBuffer.get() != 0 || !freed.compareAndSet(false, true)) wrong.incrementAndGet()
            if (inner.position() > 0) dropped.addAndGet(inner.position() / REPLY)
            out.decrementAndGet()
        }
    }

    private val turns = ReplyTurns(memory, 64) { Thread.currentThread() === loop }

    private fun alone(block: () -> Unit) {
        if (atTheBuffer.incrementAndGet() != 1) wrong.incrementAndGet()
        block()
        atTheBuffer.decrementAndGet()
    }

    private fun offer() {
        val came =
            turns.lend(REPLY) {
                alone { it.writeInt(1) }
            }
        if (came == Queueing.Queued) queued.incrementAndGet()
    }

    private fun sendWhatIsOwed() {
        if (!turns.takeOwed()) return
        alone { sent.addAndGet(turns.owed().remaining() / REPLY) }
        turns.released()
    }

    /** A reply of any thread. */
    @Operation
    fun reply() = offer()

    /** A pass of the connection's thread: two replies, and their send. */
    @Operation(nonParallelGroup = "loop")
    fun pass() {
        loop = Thread.currentThread()
        offer()
        offer()
        sendWhatIsOwed()
        loop = null
    }

    /** A worker sends what is owed. */
    @Operation
    fun flush() = sendWhatIsOwed()

    /** A big reply behind what is queued. */
    @Operation
    fun large() {
        if (!turns.takeAll()) return
        alone { sent.addAndGet((turns.taken()?.remaining() ?: 0) / REPLY) }
        turns.released()
    }

    /** From any thread, also during a pass. */
    @Operation(runOnce = true)
    fun end() {
        turns.end()
        ended.set(true)
    }

    @Validate
    fun everyReplyOnceAndTheMemoryBack() {
        sendWhatIsOwed()
        // Only where the operations did not: an end that was overlooked would be made good here.
        if (!ended.get()) turns.end()
        check(wrong.get() == 0) { "two were at the buffer, or it went back too early or twice" }
        check(out.get() == 0) { "${out.get()} buffers kept after the end" }
        check(queued.get() == sent.get() + dropped.get()) { "queued $queued, sent $sent, dropped at the end $dropped" }
    }

    @Test
    fun oneAtATimeInEveryOrder() =
        ModelCheckingOptions()
            .threads(3)
            .actorsPerThread(2)
            .iterations(30)
            .invocationsPerIteration(1_000)
            .check(ReplyTurnsLincheckTest::class.java)

    private companion object {
        const val REPLY = 4
    }
}
