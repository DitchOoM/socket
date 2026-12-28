@file:OptIn(InternalBufferApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

private const val PART = 4

/**
 * Two threads cut parts from one buffer while the first part is freed, over the real [SharedRun]: whatever the order, no two parts lie on one
 * another, the buffer goes back once, after its last part, and nothing is cut from it then.
 *
 * [CutsWithoutHoldingModel] is the control: a cut that takes its bytes before it holds the buffer. It must fail.
 */
internal abstract class SharedRunModel {
    private val frees = AtomicInteger()
    private val wrong = AtomicInteger()
    private val starts = ConcurrentLinkedQueue<Int>()

    private val memory: PlatformBuffer = BufferFactory.managed().allocate((PART * 3).bytes)
    protected val whole: PlatformBuffer =
        object : PlatformBuffer by memory, BufferWrapper {
            override fun wrapped(): PlatformBuffer = memory

            override fun freeNativeMemory() {
                frees.incrementAndGet()
            }
        }

    protected interface Parts {
        fun next(): Int

        fun free(at: Int)
    }

    protected abstract val parts: Parts

    @Operation(runOnce = true)
    fun freesTheFirst() = parts.free(0)

    @Operation
    fun cutsAndFrees() {
        val at = parts.next()
        if (at == SharedRun.NONE) return
        if (frees.get() != 0) wrong.incrementAndGet()
        starts.add(at)
        parts.free(at)
    }

    @Validate
    fun wholeGoesBackOnce() {
        check(wrong.get() == 0) { "a part of a buffer that went back" }
        check(starts.distinct().size == starts.size && 0 !in starts) { "parts at $starts" }
        check(frees.get() == 1) { "freed ${frees.get()} times" }
    }
}

internal class RealSharedRunModel : SharedRunModel() {
    override val parts =
        object : Parts {
            private val run = SharedRun(whole, PART)

            override fun next() = run.next(PART)

            override fun free(at: Int) = run.part(at, PART).freeNativeMemory()
        }
}

internal class CutsWithoutHoldingModel : SharedRunModel() {
    override val parts =
        object : Parts {
            private val holders = AtomicInteger(1)
            private val tail = AtomicInteger(PART)

            override fun next(): Int {
                if (holders.get() == 0) return SharedRun.NONE
                val at = tail.getAndAdd(PART)
                if (at >= PART * 3) return SharedRun.NONE
                holders.incrementAndGet()
                return at
            }

            override fun free(at: Int) {
                if (holders.decrementAndGet() == 0) whole.freeNativeMemory()
            }
        }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread { repeat(2) { actor(SharedRunModel::cutsAndFrees) } }
                thread { actor(SharedRunModel::cutsAndFrees) }
                thread { actor(SharedRunModel::freesTheFirst) }
            }
        }

class SharedRunLincheckTest {
    @Test
    fun theBufferGoesBackOnceAfterItsLastPart() = options().check(RealSharedRunModel::class.java)
}

class CutsWithoutHoldingLincheckTest {
    @Test
    fun aPartOfABufferThatWentBackIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(CutsWithoutHoldingModel::class.java) }.let { }
    }
}
