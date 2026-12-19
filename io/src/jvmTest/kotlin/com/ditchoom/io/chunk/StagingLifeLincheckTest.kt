@file:OptIn(InternalIoApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.io.InternalIoApi
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Writes that build on staging's chain while the link ends, model checked over the real [Staging]: [write] builds one byte and
 * gives its runs back, [end] ends the link. [Validate]: once the end has returned and every write is over, the factory has been
 * given back every buffer it made, whatever order the writes and the end met in.
 *
 * [SkipsSettledModel] is the control: a write that never meets the link's state when its runs are back. It MUST fail.
 */
abstract class StagingLifeModel {
    private val made = AtomicInteger()
    private val freed = AtomicInteger()
    private val ended = AtomicBoolean()

    private val factory =
        object : BufferFactory by BufferFactory.managed() {
            override fun allocate(
                size: ByteCount,
                byteOrder: ByteOrder,
            ): PlatformBuffer {
                made.incrementAndGet()
                return Counted(BufferFactory.managed().allocate(size, byteOrder))
            }
        }

    private inner class Counted(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner {
        private val gone = AtomicBoolean()

        override fun freeNativeMemory() {
            if (gone.compareAndSet(false, true)) freed.incrementAndGet()
            inner.freeNativeMemory()
        }
    }

    protected val staging = Staging(factory)

    protected abstract fun over(staging: Staging)

    @Operation
    fun write() {
        val chain = staging.chain()
        chain.writeByte(1)
        chain.release()
        over(staging)
    }

    @Operation
    fun end() {
        staging.close()
        ended.set(true)
    }

    @Validate
    fun nothingOutlivesTheEnd() {
        check(!ended.get() || made.get() == freed.get()) { "made ${made.get()}, freed ${freed.get()} after the link ended" }
    }
}

class RealStagingLifeModel : StagingLifeModel() {
    override fun over(staging: Staging) = staging.settled()
}

class SkipsSettledModel : StagingLifeModel() {
    override fun over(staging: Staging) = Unit
}

private fun options(): ModelCheckingOptions =
    ModelCheckingOptions()
        .threads(2)
        .actorsPerThread(2)
        .actorsBefore(0)
        .actorsAfter(0)
        .iterations(50)
        .invocationsPerIteration(1000)

class StagingLifeLincheckTest {
    @Test
    fun noRunOutlivesTheLinkWhateverOrderTheWritesAndTheEndMeet() {
        options().check(RealStagingLifeModel::class.java)
    }
}

class SkipsSettledLincheckTest {
    @Test
    fun aWriteThatNeverMeetsTheLinksStateIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(SkipsSettledModel::class.java) }
    }
}
