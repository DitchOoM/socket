@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.io.message

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** A reader holds a part of a message and lends it again while the channel is left: every buffer goes back once. */
internal open class HeldPartModel {
    private val out = AtomicInteger(0)
    private val done = AtomicInteger(0)

    private inner class Counts : BufferFactory by BufferFactory.managed() {
        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            out.incrementAndGet()
            return Counted(BufferFactory.managed().allocate(size, byteOrder))
        }
    }

    private inner class Counted(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = inner

        override fun freeNativeMemory() {
            out.decrementAndGet()
        }
    }

    protected val held = HeldPart(Counts())

    private fun piece(): ReadBuffer {
        val piece = BufferFactory.managed().allocate(4.bytes)
        piece.writeInt(1)
        piece.resetForRead()
        return piece
    }

    @Operation
    fun hold() {
        held.add(piece())
        done.incrementAndGet()
    }

    @Operation
    fun lendAgain() {
        if (held.size > 0) held.takeFirst().let { if (it.hasRemaining()) it.freeIfNeeded() }
        done.incrementAndGet()
    }

    @Operation
    fun left() {
        leave()
        done.incrementAndGet()
    }

    protected open fun leave() = held.leave()

    @Validate
    fun validate() {
        if (done.get() == OPERATIONS) check(out.get() == 0) { "${out.get()} buffers are still out" }
    }

    internal companion object {
        const val OPERATIONS = 4
    }
}

/** Control: a leaver that looks whether anything is held, and leaves no word when nothing is. */
internal class LeaveWithoutATurnModel : HeldPartModel() {
    override fun leave() {
        if (held.size == 0) return
        held.leave()
    }
}

private fun heldOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(HeldPartModel::hold)
                    actor(HeldPartModel::lendAgain)
                    actor(HeldPartModel::hold)
                }
                thread { actor(HeldPartModel::left) }
            }
        }

class HeldPartLincheckTest {
    @Test
    fun whatIsHeldGoesBackOnceWhoeverLeaves() {
        heldOptions().check(HeldPartModel::class.java)
    }

    @Test
    fun aLeaverThatOnlyLooksLeavesABufferOut() {
        assertFailsWith<LincheckAssertionError> { heldOptions().check(LeaveWithoutATurnModel::class.java) }
    }
}
