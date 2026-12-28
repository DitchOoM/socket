@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A message of two buffers ([GroupMember]) whose caller leaves while a link that copies its gathers still owes them: the caller and the
 * link's thread meet at every step, over the real [PackingWriter]. The message is behind another one, so none of it, one buffer or both may
 * be in a gather as the caller leaves. Whatever the order: the link never reads the caller's memory after the caller has it back, what goes
 * out is whole messages, the caller is answered once, and every copy made for it went back once.
 *
 * [GoesAtOnceModel] is the control: a caller that goes the moment it is cancelled. It must fail.
 */
internal abstract class GroupLeavesModel {
    private val wire = StringBuffer()
    private val copiesOut = AtomicInteger()
    private val freedTwice = AtomicInteger()
    private val asked = AtomicInteger()
    private val answers = AtomicInteger()
    private val wrongEnds = AtomicInteger()
    private val settled = AtomicBoolean()
    private val cancelled = Job()
    private val inFlight = AtomicReference<Gather>(Gather.None)

    private sealed interface Gather {
        data object None : Gather

        /** The first write of one, not copied yet. */
        class Of(
            val first: PendingWrite,
            val count: Int,
        ) : Gather
    }

    private inner class Copy(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        CloseableBuffer,
        BufferWrapper {
        private val freed = AtomicBoolean()
        override val isFreed: Boolean get() = freed.get()

        override fun wrapped(): PlatformBuffer = inner

        override fun freeNativeMemory() {
            if (freed.compareAndSet(false, true)) copiesOut.decrementAndGet() else freedTwice.incrementAndGet()
        }
    }

    private val sink =
        object : GatherSink {
            override fun gather(
                first: PendingWrite,
                count: Int,
            ) = inFlight.set(Gather.Of(first, count))

            override fun takenCancelled() = Unit

            override val cancelledCaller get() = CancelledCaller.Leaves

            override val copies: BufferFactory =
                object : BufferFactory by BufferFactory.managed() {
                    override fun allocate(
                        size: ByteCount,
                        byteOrder: ByteOrder,
                    ): PlatformBuffer {
                        copiesOut.incrementAndGet()
                        return Copy(BufferFactory.managed().allocate(size, byteOrder))
                    }
                }
        }

    protected val writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }

    /** One octet of the caller's, which has another value once the caller has it back. */
    private fun octet(value: Char): PlatformBuffer =
        BufferFactory.managed().allocate(1.bytes).also {
            it.writeByte(value.code.toByte())
            it.resetForRead()
        }

    protected fun overwritten(buffers: List<ReadBuffer>) = buffers.forEach { (it as PlatformBuffer).set(0, '!'.code.toByte()) }

    protected abstract suspend fun sends(message: List<ReadBuffer>)

    private suspend fun message(
        first: Char,
        second: Char,
    ) {
        val lent = listOf(octet(first), octet(second))
        try {
            sends(lent)
        } finally {
            overwritten(lent)
        }
    }

    private fun started(
        context: CoroutineContext,
        block: suspend () -> Unit,
    ) {
        asked.incrementAndGet()
        block.startCoroutine(
            object : Continuation<Unit> {
                override val context = context

                override fun resumeWith(result: Result<Unit>) {
                    answers.incrementAndGet()
                    val why = result.exceptionOrNull()
                    if (why != null && why !is CancellationException) wrongEnds.incrementAndGet()
                }
            },
        )
    }

    @Operation(runOnce = true)
    fun other() = started(Job()) { message('x', 'y') }

    @Operation(runOnce = true)
    fun send() = started(cancelled) { message('a', 'b') }

    @Operation(runOnce = true)
    fun leave() = cancelled.cancel()

    /** The link copies the gather in flight, says so, and then has written all of it. */
    @Operation(nonParallelGroup = "link")
    fun link() {
        val now = inFlight.getAndSet(Gather.None)
        if (now !is Gather.Of) return
        var w: PendingWrite? = now.first
        var bytes = 0L
        repeat(now.count) {
            val it = w!!
            for (i in 0 until it.unsent) wire.append(it.buffer[it.unsentFrom + i].toInt().toChar())
            bytes += it.unsent
            w = it.nextInBatch
        }
        writer.gatherCopied()
        writer.gatherDone(bytes)
    }

    @Operation(nonParallelGroup = "link")
    fun settle() {
        repeat(STEPS) { link() }
        settled.set(true)
    }

    @Validate
    fun messagesAreWholeAndEverythingWentBack() {
        if (!settled.get()) return
        check(wire.toString() in WHOLE) { "on the wire: $wire" }
        check(answers.get() == asked.get()) { "${answers.get()} answers to ${asked.get()} callers" }
        check(wrongEnds.get() == 0) { "a caller that left was told something else than its cancellation" }
        check(freedTwice.get() == 0) { "a copy was given back twice" }
        check(copiesOut.get() == 0) { "${copiesOut.get()} copies are left" }
    }

    private companion object {
        const val STEPS = 4
        val WHOLE = setOf("", "xy", "ab", "xyab", "abxy")
    }
}

internal class RealGroupLeavesModel : GroupLeavesModel() {
    override suspend fun sends(message: List<ReadBuffer>) {
        writer.writeGroup(message)
    }
}

internal class GoesAtOnceModel : GroupLeavesModel() {
    override suspend fun sends(message: List<ReadBuffer>) {
        // Its memory is its own again with the cancel, whatever the link still reads.
        currentCoroutineContext()[Job]!!.invokeOnCompletion { overwritten(message) }
        writer.writeGroup(message)
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(2_000)
        .addCustomScenario {
            // Behind another message: queued as the link takes it or as its caller leaves.
            initial {
                actor(GroupLeavesModel::other)
                actor(GroupLeavesModel::send)
            }
            parallel {
                thread {
                    actor(GroupLeavesModel::link)
                    actor(GroupLeavesModel::link)
                }
                thread { actor(GroupLeavesModel::leave) }
            }
            post { actor(GroupLeavesModel::settle) }
        }.addCustomScenario {
            // On a free link: in the gather as its caller leaves.
            parallel {
                thread { actor(GroupLeavesModel::send) }
                thread { actor(GroupLeavesModel::leave) }
                thread { actor(GroupLeavesModel::link) }
            }
            post { actor(GroupLeavesModel::settle) }
        }

class GroupLeavesLincheckTest {
    @Test
    fun aCallerThatLeavesTakesItsMemoryAndNeverHalfAMessage() = options().check(RealGroupLeavesModel::class.java)
}

class GoesAtOnceLincheckTest {
    @Test
    fun aCallerThatGoesBeforeTheLinkHasItsCopyIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(GoesAtOnceModel::class.java) }.let { }
    }
}
