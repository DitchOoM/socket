package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.quic.quiche.LincheckBudget
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The idle read buffer of a connection with a buffer factory of its own, over the real [IdleRead]: two reads take and keep one, the loop's
 * tick gives it back, and the connection ends, each on a thread of its own. Whatever the order: a buffer has one holder, is not used after
 * it was freed, and each is freed exactly once by the time the connection has ended.
 *
 * [KeepsAfterTheEndModel] is the control: a read that keeps its buffer without looking whether the connection ended. It must fail.
 */
@OptIn(InternalBufferApi::class)
internal abstract class IdleReadModel {
    private val made = ConcurrentLinkedQueue<Counted>()

    /** A connection's own factory, so what it makes stays with the connection. */
    protected val own: BufferFactory =
        object : BufferFactory by BufferFactory.managed() {
            override fun allocate(
                size: ByteCount,
                byteOrder: ByteOrder,
            ): PlatformBuffer = Counted(BufferFactory.managed().allocate(size, byteOrder)).also { made += it }
        }

    protected class Counted(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = inner

        val frees = AtomicInteger()
        val violations = AtomicInteger()
        private val holders = AtomicInteger()

        fun held() {
            if (holders.incrementAndGet() != 1 || frees.get() != 0) violations.incrementAndGet()
        }

        fun letGo() {
            holders.decrementAndGet()
        }

        override fun freeNativeMemory() {
            if (holders.get() != 0) violations.incrementAndGet()
            frees.incrementAndGet()
        }
    }

    protected val idle = IdleRead()

    protected abstract fun keep(buffer: IdleBuffer)

    private fun read(capacity: Int) {
        val got = idle.take(capacity, own)
        val buffer = got.buffer as Counted
        buffer.held()
        buffer.letGo()
        keep(got)
    }

    @Operation
    fun reads() = read(SMALL)

    @Operation
    fun readsMore() = read(LARGE)

    /** The loop: nothing was read for a while. */
    @Operation(nonParallelGroup = "loop")
    fun ticks() = idle.seat.ticked().let { }

    @Operation(nonParallelGroup = "loop", runOnce = true)
    fun ends() = idle.close()

    @Validate
    fun eachIsFreedOnce() {
        idle.close()
        check(made.all { it.violations.get() == 0 }) { "a buffer had two holders or was used after it was freed" }
        check(made.all { it.frees.get() == 1 }) { "frees of each buffer: ${made.map { it.frees.get() }}" }
    }

    private companion object {
        const val SMALL = 8
        const val LARGE = 16
    }
}

internal class RealIdleReadModel : IdleReadModel() {
    override fun keep(buffer: IdleBuffer) = idle.keep(buffer, own)
}

internal class KeepsAfterTheEndModel : IdleReadModel() {
    private val kept = ConcurrentLinkedQueue<IdleBuffer>()

    override fun keep(buffer: IdleBuffer) {
        kept += buffer
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(LincheckBudget.scaled(3_000))
        .addCustomScenario {
            initial { actor(IdleReadModel::reads) }
            parallel {
                thread {
                    actor(IdleReadModel::reads)
                    actor(IdleReadModel::readsMore)
                }
                thread { actor(IdleReadModel::readsMore) }
                thread {
                    actor(IdleReadModel::ticks)
                    actor(IdleReadModel::ends)
                }
            }
        }

class IdleReadLincheckTest {
    @Test
    fun aKeptBufferHasOneHolderAndGoesBackOnce() = options().check(RealIdleReadModel::class.java)
}

class KeepsAfterTheEndLincheckTest {
    @Test
    fun aBufferKeptByAConnectionThatEndedIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(KeepsAfterTheEndModel::class.java) }.let { }
    }
}
