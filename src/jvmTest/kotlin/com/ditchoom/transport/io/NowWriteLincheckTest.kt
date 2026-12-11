package com.ditchoom.transport.io

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * [PackingWriter.writeNow]'s one reused write, model checked: callers write at once from any thread, each falling back to
 * a write of its own when refused, and the socket takes a gather whenever it likes. [Validate]: every buffer was sent
 * exactly once, and the writers that had to wait were told.
 *
 * [UnclaimedModel] is the control: the reused write with nothing making it one caller's. It MUST fail.
 */
@Param(name = "id", gen = IntGen::class, conf = "0:3")
abstract class NowWriteModel {
    /** Parks every gather until [complete], as a socket whose buffer is full does. */
    private inner class ParkingSink : GatherSink {
        lateinit var writer: PackingWriter
        val parked = AtomicBoolean()

        override fun gather(
            first: PendingWrite,
            count: Int,
        ) {
            parked.set(true)
        }

        override fun takenCancelled() = error("nobody is cancelled")

        fun complete() {
            if (!parked.compareAndSet(true, false)) return
            var write: PendingWrite? = writer.stagedFirst
            var bytes = 0L
            repeat(writer.stagedCount) {
                sent += write!!.buffer
                bytes += write!!.unsent
                write = write!!.nextInBatch
            }
            writer.gatherDone(bytes)
        }
    }

    private val sink = ParkingSink()
    internal val writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }.also { sink.writer = it }
    private val sent = ConcurrentLinkedQueue<ReadBuffer>()
    private val offered = ConcurrentLinkedQueue<Int>()
    private val finished = AtomicBoolean()
    private val buffers = Array(IDS) { filled() }

    internal class Own(
        override val buffer: ReadBuffer,
    ) : PendingWrite() {
        override fun written() = Unit

        override fun failed(cause: Throwable) = throw cause
    }

    @Operation
    fun write(
        @Param(name = "id") id: Int,
    ) {
        offered += id
        offer(buffers[id])
    }

    protected abstract fun offer(buffer: PlatformBuffer)

    /** A caller that waits looks again. */
    protected abstract fun look()

    @Operation(nonParallelGroup = "socket")
    fun complete() {
        sink.complete()
        look()
    }

    @Operation(nonParallelGroup = "socket")
    fun finish() {
        repeat(IDS + 2) { complete() }
        finished.set(true)
    }

    @Validate
    fun everyBufferWasSentOnce() {
        if (!finished.get()) return
        val ids = sent.map { buffers.indexOfFirst { buffer -> buffer === it } }
        check(ids.sorted() == offered.sorted()) { "offered $offered, sent $ids" }
    }

    private companion object {
        fun filled(): PlatformBuffer =
            BufferFactory.managed().allocate(1.bytes).also {
                it.writeByte(1)
                it.resetForRead()
            }
    }
}

class ClaimedModel : NowWriteModel() {
    private val waiting = ConcurrentLinkedQueue<NowWrite>()

    override fun offer(buffer: PlatformBuffer) {
        when (val now = writer.writeNow(buffer)) {
            Unit -> Unit
            is NowWrite -> waiting += now
            else -> writer.submit(Own(buffer).also { it.arm() })
        }
    }

    override fun look() {
        val now = waiting.poll() ?: return
        if (now.look() === now) waiting += now
    }
}

/** The control. */
class UnclaimedModel : NowWriteModel() {
    private class Reused : PendingWrite() {
        override var buffer: ReadBuffer = ReadBuffer.EMPTY_BUFFER

        override fun written() = Unit

        override fun failed(cause: Throwable) = throw cause
    }

    private val reused = Reused()

    override fun offer(buffer: PlatformBuffer) {
        reused.buffer = buffer
        reused.arm()
        writer.submit(reused)
    }

    override fun look() = Unit
}

private const val IDS = 4

// Only the scenarios below: a random one could write the same buffer twice at once.
private fun nowWriteOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(10_000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(NowWriteModel::write, 0)
                    actor(NowWriteModel::write, 1)
                }
                thread { actor(NowWriteModel::write, 2) }
                thread {
                    actor(NowWriteModel::complete)
                    actor(NowWriteModel::complete)
                }
            }
            post { actor(NowWriteModel::finish) }
        }

class NowWriteLincheckTest {
    @Test
    fun everyBufferIsSentOnce() {
        nowWriteOptions().check(ClaimedModel::class.java)
    }

    @Test
    fun aReusedWriteNobodyClaimsLosesOne() {
        assertFailsWith<LincheckAssertionError> { nowWriteOptions().check(UnclaimedModel::class.java) }
    }
}
