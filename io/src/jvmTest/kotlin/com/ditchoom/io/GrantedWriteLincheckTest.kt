@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertFailsWith

private const val LENT: Byte = 1
private const val OWNERS: Byte = 90
private const val BYTES = 2

/**
 * A write was granted. Its writer begins on it and an owner asks for its buffer, on a thread each. Whoever has the turn first opens the
 * write; the other never touches the owner's buffer after that, not its bytes, its position or its limit, and the write goes out once and whole.
 *
 * [OpensInTwoStepsModel] is the control: a writer that says in one turn that it opens the write, and opens it in the next. It must fail.
 */
abstract class GrantedWriteModel {
    private val lent =
        BufferFactory.managed().allocate(BYTES.bytes).also { b ->
            repeat(BYTES) { b.writeByte(LENT) }
            b.resetForRead()
        }
    internal val granted: List<ReadBuffer> = listOf(lent)

    /** The write before was the last number an Int has, so the next one's is the lowest: it is the later one all the same. */
    internal val portions = Portions(BufferFactory.managed()).also { it.portion.opened = Int.MAX_VALUE }
    private val strange = AtomicInteger()
    private val went = AtomicInteger()
    private val moved = AtomicInteger()
    private val back = AtomicInteger()

    /** Reads the memory in the portion's steps, as a link that seals does. */
    private val link =
        object : ByteLink {
            override val info: LinkInfo get() = LinkInfo.ByteStream

            override suspend fun read(
                into: WriteBuffer,
                to: LinkReads,
            ) = Unit

            override suspend fun write(
                portion: Portion,
                to: LinkWrites,
            ) {
                while (portion.begin()) {
                    if (portion.current.readByte() != LENT) strange.incrementAndGet()
                    went.incrementAndGet()
                    portion.rest()
                }
            }

            override suspend fun letGo(portion: Portion): LetGo {
                portion.letGo()
                return LetGo.Now
            }

            override suspend fun finish(to: LinkWrites) = Unit

            override fun stop(code: EndCode) = Unit

            override suspend fun abort(code: EndCode) = Unit

            override suspend fun close() = Unit
        }

    internal abstract suspend fun opens()

    @Operation(runOnce = true)
    fun writes() =
        running {
            opens()
            while (portions.portion.isUnderWay) {
                link.write(portions.portion, NoWrites)
                portions.portion.turns.holding(Place.Cuts) { portions.goOn(ended = false) }
            }
            ownersStill()
        }

    @Operation(runOnce = true)
    fun wantsItBack() =
        running {
            check(portions.letGo(lent, link, granted, NUMBER) == LetGo.Now)
            for (i in 0 until BYTES) lent.set(i, OWNERS)
            lent.setLimit(BYTES)
            lent.position(1)
            back.set(1)
        }

    private fun ownersStill() {
        if (back.get() == 1 && (lent.position() != 1 || lent.limit() != BYTES)) moved.incrementAndGet()
    }

    @Validate
    fun theWriteWentAsItWasLentAndTheBufferIsItsOwners() {
        ownersStill()
        check(strange.get() == 0) { "${strange.get()} bytes went that were not lent" }
        check(went.get() == BYTES) { "${went.get()} bytes went of $BYTES" }
        check(moved.get() == 0) { "the buffer was moved after its owner had it back" }
    }

    private fun running(block: suspend () -> Unit) =
        block.startCoroutine(
            object : Continuation<Unit> {
                override val context: CoroutineContext get() = EmptyCoroutineContext

                override fun resumeWith(result: Result<Unit>) = result.getOrThrow()
            },
        )

    private object NoWrites : LinkWrites {
        override fun written() = Unit

        override fun ended(end: com.ditchoom.outcome.End) = Unit
    }

    internal companion object {
        const val NUMBER = Int.MIN_VALUE
    }
}

class OpensInOneStepModel : GrantedWriteModel() {
    override suspend fun opens() {
        portions.portion.turns.holding(Place.Cuts) { portions.begin(granted, NUMBER) }
    }
}

class OpensInTwoStepsModel : GrantedWriteModel() {
    override suspend fun opens() {
        val portion = portions.portion
        val mine =
            portion.turns.holding(Place.Cuts) {
                (NUMBER - portion.opened > 0).also { portion.opened = NUMBER }
            }
        portions.portion.turns.holding(Place.Cuts) {
            if (mine) portions.of(granted)
            portions.goOn(ended = false)
        }
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(10_000)
        .addCustomScenario {
            parallel {
                thread { actor(GrantedWriteModel::writes) }
                thread { actor(GrantedWriteModel::wantsItBack) }
            }
        }

class GrantedWriteLincheckTest {
    @Test
    fun theWriterAndAnOwnerOpenAWriteOnce() = options().check(OpensInOneStepModel::class.java)

    @Test
    fun aWriterThatOpensInTwoStepsIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(OpensInTwoStepsModel::class.java) }.let { }
    }
}
