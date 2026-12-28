@file:OptIn(InternalBufferApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.pipe

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.isolateSegmentTable
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.testkit.VirtualClock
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

private const val SIZE = 8

/**
 * One write lent through the real [TunnelPipe], model checked: the lane takes what is lent and lets go of it, and the stream is lost on a third
 * thread. The writer gets its bytes back only when the lane has let go of them, is told that they went only when the lane had them, and does
 * not wait for good once the stream is gone.
 *
 * [LeavesTooEarlyModel] is the control: a writer that does not wait for the lane. It must fail.
 */
abstract class LentWriteModel {
    init {
        // Buffer's table of segments outlives a run and is not rewound; it has its own model check in buffer.
        isolateSegmentTable()
    }

    protected val pipe = TunnelPipe(BufferFactory.managed(), VirtualClock(), SIZE)
    protected val bytes = BufferFactory.managed().allocate(SIZE.bytes).also { it.setLimit(SIZE) }

    private val laneHolds = AtomicBoolean()
    private val laneHad = AtomicBoolean()
    private val back = AtomicInteger()
    private val underTheLane = AtomicInteger()
    private val toldInVain = AtomicInteger()
    private val lost = AtomicBoolean()
    private val asked = AtomicBoolean()

    protected abstract suspend fun writes(): Any

    @Operation(runOnce = true)
    fun write() {
        val write: suspend () -> Any = { writes() }
        write.startCoroutine(
            object : Continuation<Any> {
                override val context: CoroutineContext get() = EmptyCoroutineContext

                override fun resumeWith(result: Result<Any>) {
                    if (laneHolds.get()) underTheLane.incrementAndGet()
                    if (result.getOrThrow() == Unit && !laneHad.get()) toldInVain.incrementAndGet()
                    back.incrementAndGet()
                }
            },
        )
        asked.set(true)
    }

    @Operation(nonParallelGroup = "lane")
    fun flush() {
        // Said before the bytes are looked at: from the take on they are the lane's.
        laneHolds.set(true)
        val lent = pipe.takeOutbound()
        if (lent == TunnelPipe.NONE || lent == TunnelPipe.FINISH) return laneHolds.set(false)
        laneHad.set(true)
        laneHolds.set(false)
        byteSegmentsOf(lent).close()
    }

    /** A flush whose peer takes nothing: the lane gives back what it was lent, which may be lost by then. */
    @Operation(nonParallelGroup = "lane")
    fun flushWithoutRoom() {
        laneHolds.set(true)
        val lent = pipe.takeOutbound()
        if (lent == TunnelPipe.NONE || lent == TunnelPipe.FINISH) return laneHolds.set(false)
        laneHolds.set(false)
        pipe.noRoom(lent)
    }

    @Operation(runOnce = true)
    fun lose() {
        pipe.endWrites(End.Lost(LossKind.Other))
        lost.set(true)
    }

    @Validate
    fun theWriterHasItsBytesBack() {
        check(back.get() <= 1) { "answered ${back.get()} times" }
        check(toldInVain.get() == 0) { "told that bytes went which the lane never had" }
        check(!lost.get() || !asked.get() || back.get() == 1) { "waits for a stream that is gone" }
        check(back.get() == 0 || bytes.limit() == SIZE) { "the caller's limit is ${bytes.limit()}" }
    }
}

class RealLentWriteModel : LentWriteModel() {
    override suspend fun writes(): Any {
        val now = pipe.writeNow(bytes)
        // One writer, so the turn is free: what is no end and no success is a piece in flight.
        return if (now === Unit || now is End || now === NotNow) now else pipe.lentWrite(bytes)
    }
}

class LeavesTooEarlyModel : LentWriteModel() {
    override suspend fun writes(): Any = pipe.writeNow(bytes).let { if (it is End) it else Unit }
}

private fun options() =
    ModelCheckingOptions()
        .threads(3)
        .actorsPerThread(2)
        .actorsBefore(0)
        .actorsAfter(0)
        .iterations(8)
        .invocationsPerIteration(500)

class TunnelPipeLincheckTest {
    @Test
    fun aWriterGetsItsBytesBackFromTheLaneAndNeverWaitsForALostStream() = options().check(RealLentWriteModel::class.java)
}

class LeavesTooEarlyLincheckTest {
    @Test
    fun aWriterThatDoesNotWaitForTheLaneIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(LeavesTooEarlyModel::class.java) }.let { }
    }
}
