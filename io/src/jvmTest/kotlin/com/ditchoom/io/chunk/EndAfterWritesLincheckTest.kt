@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlinx.coroutines.CancellationException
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
 * them cancelled, the finish, and a socket that takes one byte at a time, reading the callers' memory in place. [Validate]: what went before
 * the end of the link is whole messages, one after another, nothing went after it, nothing was read of a caller that had left, and everybody
 * was answered, with nothing but its own cancel or the end of the link. The first writer may be cancelled at any step, from the one that asks
 * for the link on. A message goes in one gather ([OneGatherChecked]) or in two ([SplitChecked]); the end waits for every write
 * ([PackingWriter.endAfterWrites]) or for the one that began ([CloseChecked], [PackingWriter.finish]).
 *
 * The controls MUST fail: [EndsBetweenGathersModel], a finish that waits for the gather in flight alone and not for the message it is a part
 * of, and [EachBufferAloneModel], where a cancelled message is settled buffer by buffer.
 */
abstract class EndAfterWritesModel {
    /** What the socket took, a letter for each byte, and `.` for the end. */
    protected val wire = StringBuffer()
    private val owed = AtomicInteger()

    /** What no caller may hear. */
    private val unheardOf = AtomicReference("")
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

            override val cancelledCaller get() = CancelledCaller.WaitsForTheGather

            // Settled before the socket's next step.
            override fun abandoned(expired: Boolean) = Unit
        }
    protected val writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }
    private val cancelled = Job()

    /** [text] in the caller's memory, which is its own again, and has other bytes, once [block] returned. */
    private suspend fun lent(
        text: String,
        block: suspend (ReadBuffer) -> Unit,
    ) {
        val memory = BufferFactory.managed().allocate(text.length.bytes)
        text.forEach { memory.writeByte(it.code.toByte()) }
        memory.resetForRead()
        try {
            block(memory)
        } finally {
            for (i in text.indices) memory.set(i, '!'.code.toByte())
        }
    }

    /** One message of two buffers in one gather. */
    protected suspend fun gathered(letter: Char) =
        lent("$letter") { first -> lent("$letter") { second -> writer.writeGroup(listOf(first, second)) } }

    /** One message in two gathers, one after the other. */
    protected suspend fun split(letter: Char) = lent("$letter$letter") { writer.writeStaged(listOf(it), OneByteAtATime) }

    /** The two buffers of a message as two writes. */
    protected fun apart(
        letter: Char,
        context: CoroutineContext,
    ) = repeat(2) { started(context) { lent("$letter") { writer.write(it) } } }

    private object OneByteAtATime : StagedPieces {
        override fun takes(buffer: ReadBuffer) = true

        override val bytes = 1

        override fun put(
            source: ReadBuffer,
            from: Int,
            length: Int,
        ): ReadBuffer = BufferFactory.managed().allocate(length.bytes).also { it.set(0, source, from, length) }
    }

    protected open fun send(
        letter: Char,
        context: CoroutineContext,
    ) = started(context) { split(letter) }

    protected fun started(
        context: CoroutineContext,
        block: suspend () -> Unit,
    ) {
        asked()
        block.startCoroutine(
            object : Continuation<Unit> {
                override val context = context

                override fun resumeWith(result: Result<Unit>) {
                    val failure = result.exceptionOrNull()
                    if (failure != null && failure !is CancellationException && failure !is LinkOver) unheardOf.set("$failure")
                    answered()
                }
            },
        )
    }

    protected fun asked() = owed.incrementAndGet().let { }

    protected fun answered() = owed.decrementAndGet().let { }

    /** The end of the link, as the writes it refuses hear it. */
    protected class LinkOver : IllegalStateException("over")

    @Operation(nonParallelGroup = "a")
    fun writeA() = send('a', cancelled)

    @Operation(nonParallelGroup = "b")
    fun writeB() = send('b', Job())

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
        check(inFlight.get() == Gather.None) { "the socket is still owed bytes" }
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
        check(unheardOf.get() == "") { "a caller heard ${unheardOf.get()} after $sent" }
        check(owed.get() == 0) { "${owed.get()} callers were never answered after $sent" }
    }

    private companion object {
        const val STEPS = 12
        val WHOLE = setOf("", "aa", "bb", "aabb", "bbaa")
    }
}

open class SplitChecked : EndAfterWritesModel() {
    override fun end() =
        started(Job()) {
            writer.endAfterWrites(LinkOver())
            wire.append('.')
        }
}

class OneGatherChecked : SplitChecked() {
    override fun send(
        letter: Char,
        context: CoroutineContext,
    ) = started(context) { gathered(letter) }
}

/** The end is a close: it waits for the message that began, and the others fail. */
class CloseChecked : EndAfterWritesModel() {
    override fun end() {
        asked()
        writer.finish(LinkOver()) {
            wire.append('.')
            answered()
        }
    }
}

/** The control: each buffer of a cancelled message is taken back or sent for itself. */
class EachBufferAloneModel : SplitChecked() {
    override fun send(
        letter: Char,
        context: CoroutineContext,
    ) = apart(letter, context)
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
        }.addCustomScenario {
            // The link is free: the first writer is cancelled as it takes it, while another comes.
            parallel {
                thread { actor(EndAfterWritesModel::writeA) }
                thread { actor(EndAfterWritesModel::cancelA) }
                thread { actor(EndAfterWritesModel::writeB) }
            }
            post {
                actor(EndAfterWritesModel::settle)
                actor(EndAfterWritesModel::finish)
                actor(EndAfterWritesModel::settle)
            }
        }.addCustomScenario {
            // The same, with the end of the link in the other's place.
            parallel {
                thread { actor(EndAfterWritesModel::writeA) }
                thread { actor(EndAfterWritesModel::cancelA) }
                thread { actor(EndAfterWritesModel::finish) }
            }
            post { actor(EndAfterWritesModel::settle) }
        }

class EndAfterWritesLincheckTest {
    @Test
    fun theEndComesBehindWholeMessages() {
        endOptions().check(OneGatherChecked::class.java)
    }

    @Test
    fun theEndComesBehindMessagesOfSeveralGathers() {
        endOptions().check(SplitChecked::class.java)
    }

    @Test
    fun aCloseComesBehindTheMessageThatBegan() {
        endOptions().check(CloseChecked::class.java)
    }

    @Test
    fun aMessageSettledBufferByBufferIsCut() {
        val failure = assertFailsWith<LincheckAssertionError> { endOptions().check(EachBufferAloneModel::class.java) }
        assertContains(failure.message.orEmpty(), "a part of a message went")
    }

    @Test
    fun anEndBetweenTwoGathersCutsAMessage() {
        val failure = assertFailsWith<LincheckAssertionError> { endOptions().check(EndsBetweenGathersModel::class.java) }
        assertContains(failure.message.orEmpty(), "went")
    }
}
