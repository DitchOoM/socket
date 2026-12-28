package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A cancelled [NowWrite] caller and the kernel's end of the write, model checked: the caller leaves (cancelled while its
 * bytes are in a gather that reads its memory in place) and the gather ends, from different threads, then the link's next
 * caller reuses the write. [Validate]: the caller never returned while the kernel still read, and was never left waiting.
 *
 * [LeavesAtOnceModel] (the old behaviour, a sink that lets its cancelled caller leave) and [WatchesTheStateModel] (waits
 * on the reusable write's own watcher, which [PendingWrite.arm] clears for the next caller) are the controls. They MUST fail.
 */
abstract class NowWriteCancelModel {
    protected val reading = AtomicBoolean(true)
    private val returned = AtomicBoolean()
    private val ended = AtomicBoolean()
    private val underTheKernel = AtomicBoolean()

    /** The caller, cancelled: leaves [returned] only when the model says it may. */
    @Operation(nonParallelGroup = "caller")
    fun callerCancelled() {
        leave()
    }

    /** The kernel is done with the memory; the completion then ends the write. */
    @Operation(nonParallelGroup = "kernel")
    fun gatherEnds() {
        reading.set(false)
        end()
        ended.set(true)
    }

    protected fun callerReturned() {
        if (reading.get()) underTheKernel.set(true)
        returned.set(true)
    }

    protected abstract fun leave()

    protected abstract fun end()

    protected abstract fun stranded(): Boolean

    @Validate
    fun theCallerLeavesOnlyOnceTheKernelIsDoneAndIsNeverLeftWaiting() {
        check(!underTheKernel.get()) { "the caller returned while the kernel still read its buffer" }
        if (ended.get()) check(returned.get() || !stranded()) { "the write was over and its caller never told" }
    }
}

class NowWriteCancelChecked : NowWriteCancelModel() {
    private val sink =
        object : GatherSink {
            override fun gather(
                first: PendingWrite,
                count: Int,
            ) = Unit

            override fun takenCancelled() = Unit

            override val cancelledCaller get() = CancelledCaller.WaitsForTheGather
        }
    private val writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }
    private val now =
        writer.writeNow(
            BufferFactory.managed().allocate(1.bytes).also {
                it.writeByte(1)
                it.resetForRead()
            },
        ) as NowWrite
    private val waiting = AtomicReference<CompletableDeferred<Boolean>?>(null)
    private val left = AtomicBoolean()

    override fun leave() {
        val wait = now.leaving()
        if (wait == null) return callerReturned()
        waiting.set(wait)
        // The wait is awaited by the caller; the model returns it when told.
        if (wait.isCompleted) {
            finish(wait.getCompleted())
        } else {
            wait.invokeOnCompletion { finish(wait.getCompleted()) }
        }
    }

    private fun finish(frees: Boolean) {
        if (left.compareAndSet(false, true)) {
            callerReturned()
            if (frees) now.free()
        }
    }

    override fun end() {
        writer.gatherDone(1)
    }

    override fun stranded() = !left.get()
}

/** The control: the sink lets a cancelled caller leave, as every sink did. */
class LeavesAtOnceModel : NowWriteCancelModel() {
    private val sink =
        object : GatherSink {
            override fun gather(
                first: PendingWrite,
                count: Int,
            ) = Unit

            override fun takenCancelled() = Unit
        }
    private val writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }
    private val now =
        writer.writeNow(
            BufferFactory.managed().allocate(1.bytes).also {
                it.writeByte(1)
                it.resetForRead()
            },
        ) as NowWrite

    override fun leave() {
        now.leaving()
        callerReturned()
    }

    override fun end() {
        writer.gatherDone(1)
    }

    override fun stranded() = false
}

/** The control: a wait on the write's own state, which the next caller's [PendingWrite.arm] resets. */
class WatchesTheStateModel : NowWriteCancelModel() {
    private class Reused : PendingWrite() {
        override val buffer: ReadBuffer = ReadBuffer.EMPTY_BUFFER

        override fun written() = Unit

        override fun failed(cause: Throwable) = Unit
    }

    private val write = Reused().also { it.take() }
    private val watched = AtomicReference<CompletableDeferred<Unit>?>(null)

    override fun leave() {
        watched.set(write.watchOver())
        if (watched.get()!!.isCompleted) callerReturned()
    }

    override fun end() {
        write.complete()
        // The completer frees the write and the next caller takes it at once.
        write.arm()
        write.take()
    }

    override fun stranded() = watched.get()?.isCompleted != true
}

/**
 * As [NowWriteCancelChecked], with a caller that waits on and wants its memory back ([PackingWriter.goOnFromCopy]): told once the gather
 * is read from a copy, or over. The kernel's end is of a gather that wrote nothing, so the write goes on.
 */
class NowWriteLetsGoChecked : NowWriteCancelModel() {
    private val sink =
        object : GatherSink {
            override fun gather(
                first: PendingWrite,
                count: Int,
            ) = Unit

            override fun takenCancelled() = Unit

            // Nobody drives a gather that is parked in this model: the one end below is what settles it.
            override fun abandoned(expired: Boolean) = Unit

            override val cancelledCaller get() = CancelledCaller.WaitsForTheGather
        }
    private val writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }
    private val now =
        writer.writeNow(
            BufferFactory.managed().allocate(1.bytes).also {
                it.writeByte(1)
                it.resetForRead()
            },
        ) as NowWrite
    private val asked = AtomicBoolean()
    private val told = AtomicBoolean()

    override fun leave() {
        val ask: suspend () -> Unit = { now.letGo() }
        asked.set(true)
        ask.startCoroutine(
            object : Continuation<Unit> {
                override val context: CoroutineContext get() = EmptyCoroutineContext

                override fun resumeWith(result: Result<Unit>) {
                    result.getOrThrow()
                    told.set(true)
                    callerReturned()
                }
            },
        )
    }

    override fun end() = writer.gatherDone(0)

    /** One that asked after the gather came back waits for the next look of its owner, which the sink's wake makes. */
    override fun stranded() = asked.get() && !told.get() && !writer.abandonedPending
}

private fun cancelOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(10_000)
        .addCustomScenario {
            parallel {
                thread { actor(NowWriteCancelModel::callerCancelled) }
                thread { actor(NowWriteCancelModel::gatherEnds) }
            }
        }

class NowWriteCancelLincheckTest {
    @Test
    fun aCancelledCallerLeavesOnlyOnceTheKernelIsDoneAndIsAlwaysTold() {
        cancelOptions().check(NowWriteCancelChecked::class.java)
    }

    @Test
    fun aCallerThatWantsItsMemoryBackGetsItOnceTheGatherIsDoneWithIt() {
        cancelOptions().check(NowWriteLetsGoChecked::class.java)
    }

    @Test
    fun aSinkThatLetsItsCancelledCallerLeaveLetsItLeaveUnderTheKernel() {
        assertFailsWith<LincheckAssertionError> { cancelOptions().check(LeavesAtOnceModel::class.java) }
    }

    @Test
    fun aWaitOnTheReusedWritesOwnWatcherIsLostToItsReuse() {
        assertFailsWith<LincheckAssertionError> { cancelOptions().check(WatchesTheStateModel::class.java) }
    }
}
