@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlinx.coroutines.Job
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
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * The end of a link behind its writes, model checked over the real [PackingWriter]: two writers with a message of two buffers each, one of
 * them cancelled, the finish, and a socket that takes one byte at a time. [Validate]: what went before the end of the link is whole
 * messages, one after another, nothing went after it, and everybody was answered.
 *
 * [EndsBetweenGathersModel] is the control: a finish that waits for the gather in flight alone, not for the message it is a part of. It MUST fail.
 */
abstract class EndAfterWritesModel {
    /** What the socket took, a letter for each byte, and `.` for the end. */
    protected val wire = StringBuffer()
    private val owed = AtomicInteger()
    protected val inFlight = AtomicReference<Gather>(Gather.None)
    private val settled = AtomicBoolean()

    protected sealed interface Gather {
        data object None : Gather

        class Of(
            val first: PendingWrite,
        ) : Gather
    }

    private val sink =
        object : GatherSink {
            override fun gather(
                first: PendingWrite,
                count: Int,
            ) = inFlight.set(Gather.Of(first))

            override fun takenCancelled() = Unit
        }
    protected val writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }
    private val cancelled = Job()

    private fun message(letter: Char): List<ReadBuffer> =
        List(2) {
            BufferFactory.managed().allocate(1.bytes).also {
                it.writeByte(letter.code.toByte())
                it.resetForRead()
            }
        }

    protected fun started(
        context: CoroutineContext,
        block: suspend () -> Unit,
    ) {
        owed.incrementAndGet()
        block.startCoroutine(
            object : Continuation<Unit> {
                override val context = context

                override fun resumeWith(result: Result<Unit>) {
                    owed.decrementAndGet()
                }
            },
        )
    }

    @Operation(nonParallelGroup = "a")
    fun writeA() = started(cancelled) { writer.writeGroup(message('a')) }

    @Operation(nonParallelGroup = "b")
    fun writeB() = started(Job()) { writer.writeGroup(message('b')) }

    @Operation(nonParallelGroup = "cancel")
    fun cancelA() = cancelled.cancel()

    @Operation(nonParallelGroup = "end")
    fun finish() = end()

    /** The socket takes one byte of the gather in flight, if there is one; before it, writes whose callers left are settled. */
    @Operation(nonParallelGroup = "socket")
    fun socketTakesOne() {
        val now = inFlight.getAndSet(Gather.None)
        if (now !is Gather.Of) return
        if (!writer.sweepOwned()) return
        val first = writer.stagedFirst as PendingWrite
        wire.append(first.buffer[first.unsentFrom].toInt().toChar())
        tookOne()
        writer.gatherDone(1)
    }

    /** The socket takes all there is. */
    @Operation(nonParallelGroup = "socket")
    fun settle() {
        repeat(STEPS) { socketTakesOne() }
        settled.set(true)
    }

    protected abstract fun end()

    protected open fun tookOne() = Unit

    @Validate
    fun theEndFollowsWholeMessagesAndEverybodyIsAnswered() {
        if (!settled.get()) return
        val sent = wire.toString()
        val said = sent.substringBefore('.')
        check(sent.length - said.length <= 1) { "something went after the end: $sent" }
        check(said in WHOLE) { "a part of a message went: $sent" }
        check(owed.get() == 0) { "${owed.get()} callers were never answered after $sent" }
    }

    private companion object {
        const val STEPS = 8
        val WHOLE = setOf("", "aa", "bb", "aabb", "bbaa")
    }
}

class EndAfterWritesChecked : EndAfterWritesModel() {
    override fun end() =
        started(Job()) {
            writer.endAfterWrites(IllegalStateException("ended"))
            wire.append('.')
        }
}

/** The control: the end goes as soon as the gather in flight is over. */
class EndsBetweenGathersModel : EndAfterWritesModel() {
    private val asked = AtomicBoolean()

    override fun end() {
        asked.set(true)
    }

    override fun tookOne() {
        if (asked.getAndSet(false)) wire.append('.')
    }
}

private fun endOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5_000)
        .addCustomScenario {
            initial { actor(EndAfterWritesModel::writeA) }
            parallel {
                thread {
                    actor(EndAfterWritesModel::socketTakesOne)
                    actor(EndAfterWritesModel::socketTakesOne)
                }
                thread { actor(EndAfterWritesModel::writeB) }
                thread { actor(EndAfterWritesModel::finish) }
            }
            post { actor(EndAfterWritesModel::settle) }
        }.addCustomScenario {
            initial {
                actor(EndAfterWritesModel::writeA)
                actor(EndAfterWritesModel::writeB)
            }
            parallel {
                thread {
                    actor(EndAfterWritesModel::socketTakesOne)
                    actor(EndAfterWritesModel::socketTakesOne)
                }
                thread { actor(EndAfterWritesModel::cancelA) }
                thread { actor(EndAfterWritesModel::finish) }
            }
            post { actor(EndAfterWritesModel::settle) }
        }

class EndAfterWritesLincheckTest {
    @Test
    fun theEndComesBehindWholeMessages() {
        endOptions().check(EndAfterWritesChecked::class.java)
    }

    @Test
    fun anEndBetweenTwoGathersCutsAMessage() {
        val failure = assertFailsWith<LincheckAssertionError> { endOptions().check(EndsBetweenGathersModel::class.java) }
        assertContains(failure.message.orEmpty(), "went")
    }
}
