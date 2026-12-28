@file:OptIn(EngineApi::class, InternalIoApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.chunk.Leases
import com.ditchoom.sansio.EngineApi
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** More than half of a chunk: a chunk that held one piece is worth keeping for the next. */
private const val PIECE = 600

/**
 * A stream's coroutine copies pieces into chunks and closes the content, while two readers give pieces back, over the real [HeldContent], model
 * checked: a chunk is freed once and with no piece of it out, and once the content is closed and every piece is back all of its memory is.
 *
 * [NeverClosesModel] is the control: a content nobody closes keeps the chunk it had spare. It must fail.
 */
abstract class HeldContentModel {
    private val made = AtomicInteger()
    private val freed = AtomicInteger()
    private val twice = AtomicInteger()
    private val closed = AtomicBoolean()
    private val out = AtomicInteger()
    private val pieces = ConcurrentLinkedQueue<ByteSegments>()

    // 2 KiB may be unread, in chunks of 1 KiB, of which one is kept spare.
    internal val held =
        HeldContent(
            object : BufferFactory by BufferFactory.managed() {
                override fun allocate(
                    size: ByteCount,
                    byteOrder: ByteOrder,
                ): PlatformBuffer {
                    made.incrementAndGet()
                    return Counted(BufferFactory.managed().allocate(size, byteOrder))
                }
            },
            8.KiB,
        )

    private inner class Counted(
        inner: PlatformBuffer,
    ) : PlatformBuffer by inner {
        private val gone = AtomicBoolean()

        override fun freeNativeMemory() {
            if (gone.compareAndSet(false, true)) freed.incrementAndGet() else twice.incrementAndGet()
        }
    }

    protected abstract fun end()

    @Operation(nonParallelGroup = "stream")
    fun take() {
        if (closed.get()) return
        val from = BufferFactory.managed().allocate(PIECE.bytes).also { it.setLimit(PIECE) }
        val lease = Leases.lend(from, Leases.stripe())
        try {
            out.incrementAndGet()
            pieces += held.take(Lent(lease))
        } finally {
            Leases.end(lease)
        }
    }

    @Operation
    fun giveBack() {
        val piece = pieces.poll() ?: return
        piece.close()
        out.decrementAndGet()
    }

    @Operation(nonParallelGroup = "stream", runOnce = true)
    fun close() {
        end()
        closed.set(true)
    }

    @Validate
    fun allOfItIsBack() {
        check(twice.get() == 0) { "a chunk was freed twice" }
        if (out.get() > 0) check(made.get() > freed.get()) { "a piece is out and no chunk is" }
        if (closed.get() && out.get() == 0) check(made.get() == freed.get()) { "made ${made.get()}, freed ${freed.get()}" }
    }
}

class RealHeldContentModel : HeldContentModel() {
    override fun end() = held.close()
}

class NeverClosesModel : HeldContentModel() {
    override fun end() = Unit
}

private fun options() =
    ModelCheckingOptions()
        .threads(3)
        .actorsPerThread(3)
        .actorsBefore(0)
        .actorsAfter(0)
        .iterations(30)
        .invocationsPerIteration(1_000)

class HeldContentLincheckTest {
    @Test
    fun aChunkIsFreedOnceWhoeverGivesItsLastPieceBack() = options().check(RealHeldContentModel::class.java)
}

class NeverClosesLincheckTest {
    @Test
    fun aSpareChunkThatNobodyFreesIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(NeverClosesModel::class.java) }.let { }
    }
}
