@file:OptIn(InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Receives on two threads and the endpoint's close on a third, over the real [ScratchCell]: the buffer is never freed under a receive that
 * holds it, and once the endpoint ended and no receive is left it was freed exactly once.
 *
 * [FreesAtOnceModel] is the control: a close that frees the buffer whoever holds it. It must fail.
 */
abstract class ScratchCellModel {
    private val made = AtomicInteger()
    private val freed = AtomicInteger()
    private val freedUnderAReceive = AtomicInteger()
    private val holders = AtomicInteger()
    private val ended = AtomicBoolean()

    protected var latest: PlatformBuffer? = null

    protected val cell =
        ScratchCell(
            object : BufferFactory by BufferFactory.managed() {
                override fun allocate(
                    size: ByteCount,
                    byteOrder: ByteOrder,
                ): PlatformBuffer {
                    made.incrementAndGet()
                    return Counted(BufferFactory.managed().allocate(size, byteOrder)).also { latest = it }
                }
            },
            8.bytes,
        )

    private inner class Counted(
        inner: PlatformBuffer,
    ) : PlatformBuffer by inner {
        override fun freeNativeMemory() {
            if (holders.get() != 0) freedUnderAReceive.incrementAndGet()
            freed.incrementAndGet()
        }
    }

    protected abstract fun retire()

    @Operation
    fun receive() {
        if (cell.acquire() != ScratchCell.Acquired.Held) return
        holders.incrementAndGet()
        cell.buffer.writeByte(1)
        holders.decrementAndGet()
        cell.release()
    }

    @Operation(runOnce = true)
    fun close() {
        retire()
        ended.set(true)
    }

    @Validate
    fun theBufferIsFreedOnceAndByItsLastHolder() {
        check(freedUnderAReceive.get() == 0) { "freed while a receive held it" }
        check(freed.get() <= made.get()) { "freed ${freed.get()} times, made ${made.get()}" }
        check(!ended.get() || made.get() == freed.get()) { "made ${made.get()}, freed ${freed.get()} after the end" }
    }
}

class RealScratchCellModel : ScratchCellModel() {
    override fun retire() = cell.retire()
}

class FreesAtOnceModel : ScratchCellModel() {
    override fun retire() {
        cell.retire()
        latest?.freeNativeMemory()
    }
}

private fun options() =
    ModelCheckingOptions()
        .threads(3)
        .actorsPerThread(2)
        .actorsBefore(0)
        .actorsAfter(0)
        .iterations(30)
        .invocationsPerIteration(2_000)

class ScratchCellLincheckTest {
    @Test
    fun noReceiveLosesItsBufferToTheCloseAndNoneIsLeft() = options().check(RealScratchCellModel::class.java)
}

class FreesAtOnceLincheckTest {
    @Test
    fun aCloseThatFreesUnderAReceiveIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(FreesAtOnceModel::class.java) }.let { }
    }
}
