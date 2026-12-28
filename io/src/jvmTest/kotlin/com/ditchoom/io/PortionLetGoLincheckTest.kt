@file:OptIn(InternalIoApi::class, EngineApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.EngineApi
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertFailsWith

private const val HALF = 2

private fun running(block: suspend () -> Unit) =
    block.startCoroutine(
        object : Continuation<Unit> {
            override val context: CoroutineContext get() = EmptyCoroutineContext

            override fun resumeWith(result: Result<Unit>) = result.getOrThrow()
        },
    )

/**
 * A link that reads a portion in two steps, and the owner of its memory, who takes it back and writes over it: every step reads what was
 * lent, from the memory or from the copy, none of it twice and none of what the owner put there.
 *
 * [ReadsBetweenItsStepsModel] is the control: a link that ends its step before it has read. It must fail.
 */
abstract class PortionLetGoModel {
    private val lent =
        BufferFactory.managed().allocate((2 * HALF).bytes).also { b ->
            repeat(2 * HALF) { b.writeByte(it.toByte()) }
            b.resetForRead()
        }
    private val portion =
        Portion(BufferFactory.managed()).also {
            it.cut.add(lent)
            it.size = 2 * HALF
        }
    private val strange = AtomicInteger()
    private val read = AtomicInteger()
    private val back = AtomicBoolean()

    protected abstract fun step(
        portion: Portion,
        read: () -> Unit,
    )

    @Operation(nonParallelGroup = "link")
    fun reads() =
        running {
            if (portion.begin()) {
                step(portion) {
                    val now = portion.current
                    repeat(HALF) { if (now.readByte().toInt() != read.getAndIncrement()) strange.incrementAndGet() }
                }
            }
        }

    @Operation(runOnce = true)
    fun takesItBack() =
        running {
            portion.letGo()
            for (i in 0 until 2 * HALF) lent.set(i, OWNERS)
            back.set(true)
        }

    @Validate
    fun onlyWhatWasLentIsRead() {
        check(strange.get() == 0) { "${strange.get()} bytes were read that were not lent, or not in their order" }
    }

    private companion object {
        const val OWNERS: Byte = 90
    }
}

class ReadsInItsStepsModel : PortionLetGoModel() {
    override fun step(
        portion: Portion,
        read: () -> Unit,
    ) {
        read()
        portion.rest()
    }
}

class ReadsBetweenItsStepsModel : PortionLetGoModel() {
    override fun step(
        portion: Portion,
        read: () -> Unit,
    ) {
        portion.rest()
        read()
    }
}

/**
 * A write that is over marks its buffers as sent, and their owner takes them back at that moment: an owner that has them finds them where it
 * put them.
 *
 * [MarksAfterItsStepModel] is the control: a link that marks them after its step. It must fail.
 */
abstract class SentAndTakenBackModel {
    private val lent = BufferFactory.managed().allocate(HALF.bytes).also { it.position(0) }
    private val portion =
        Portion(BufferFactory.managed()).also {
            it.cut.add(lent)
            it.size = HALF
        }
    private val moved = AtomicBoolean()

    protected abstract fun marks(portion: Portion)

    @Operation(runOnce = true)
    fun goes() =
        running {
            portion.begin()
            portion.passTo { }
            if (portion.beginNow() || portion.begin()) marks(portion)
        }

    @Operation(runOnce = true)
    fun takesItBack() =
        running {
            portion.letGo()
            lent.position(0)
            if (lent.position() != 0) moved.set(true)
            theOwnersNow.set(true)
        }

    private val theOwnersNow = AtomicBoolean()

    @Validate
    fun theOwnersBufferIsWhereItPutIt() {
        check(!moved.get() && (!theOwnersNow.get() || lent.position() == 0)) { "a buffer was moved after its owner had it back" }
    }
}

class MarksInItsStepModel : SentAndTakenBackModel() {
    override fun marks(portion: Portion) {
        portion.wentWhole()
        portion.rest()
    }
}

class MarksAfterItsStepModel : SentAndTakenBackModel() {
    override fun marks(portion: Portion) {
        val buffers = portion.segments.toList()
        portion.rest()
        for (bytes in buffers) bytes.position(bytes.limit())
    }
}

private fun sentAndTakenBack(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5_000)
        .addCustomScenario {
            parallel {
                thread { actor(SentAndTakenBackModel::goes) }
                thread { actor(SentAndTakenBackModel::takesItBack) }
            }
        }

private fun options(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5_000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(PortionLetGoModel::reads)
                    actor(PortionLetGoModel::reads)
                }
                thread { actor(PortionLetGoModel::takesItBack) }
            }
        }

class PortionLetGoLincheckTest {
    @Test
    fun aStepReadsWhatWasLentWhoeverTakesTheMemoryBack() = options().check(ReadsInItsStepsModel::class.java)

    @Test
    fun aLinkThatReadsBetweenItsStepsIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(ReadsBetweenItsStepsModel::class.java) }.let { }
    }

    @Test
    fun aBufferIsNotMovedOnceItsOwnerHasItBack() = sentAndTakenBack().check(MarksInItsStepModel::class.java)

    @Test
    fun aLinkThatMovesABufferAfterItsStepIsCaught() {
        assertFailsWith<LincheckAssertionError> { sentAndTakenBack().check(MarksAfterItsStepModel::class.java) }.let { }
    }
}
