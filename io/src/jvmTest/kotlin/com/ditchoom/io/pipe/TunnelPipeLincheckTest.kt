@file:OptIn(InternalBufferApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.pipe

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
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
import kotlinx.coroutines.Job
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.reflect.KFunction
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

/**
 * As [LentWriteModel], with a caller that gives up on a third thread: the stream is reset, and the lane lets go of what it has only when it
 * gets to it. The buffer is the caller's again when its write ended, so nothing of it may be with the lane then.
 *
 * [LaneThatReadsOnModel] is the control: a lane that lets go of the bytes before it is done with them. It must fail.
 */
abstract class GivenUpWriteModel {
    init {
        isolateSegmentTable()
    }

    private val pipe = TunnelPipe(BufferFactory.managed(), VirtualClock(), SIZE)
    private val bytes = BufferFactory.managed().allocate(SIZE.bytes).also { it.setLimit(SIZE) }
    private val caller = Job()
    private val held = AtomicLong(TunnelPipe.NONE)
    protected val laneHolds = AtomicBoolean()
    private val back = AtomicInteger()
    private val underTheLane = AtomicInteger()
    private val wantedBack = AtomicInteger()
    private val asked = AtomicBoolean()

    init {
        pipe.endWith(
            object : StreamEnder {
                override fun closed() = Unit

                override fun aborted() = Unit

                override fun letGo(lent: ReadBuffer) = wantedBack.incrementAndGet().let { }
            },
        )
    }

    protected abstract fun letGoOf(lent: Long)

    private suspend fun writes(): Any {
        val now = pipe.writeNow(bytes)
        return if (now === Unit || now is End || now === NotNow) now else pipe.lentWrite(bytes)
    }

    @Operation(runOnce = true)
    fun write() {
        val write: suspend () -> Any = { writes() }
        write.startCoroutine(
            object : Continuation<Any> {
                override val context: CoroutineContext get() = caller

                override fun resumeWith(result: Result<Any>) {
                    if (laneHolds.get()) underTheLane.incrementAndGet()
                    back.incrementAndGet()
                }
            },
        )
        asked.set(true)
    }

    @Operation(runOnce = true)
    fun giveUp() = caller.cancel()

    /** The peer takes nothing of it: the lane gives back what it has in hand, whoever waits for it. */
    @Operation(nonParallelGroup = "lane")
    fun giveBack() {
        val lent = held.getAndSet(TunnelPipe.NONE)
        if (lent == TunnelPipe.NONE) return
        laneHolds.set(false)
        pipe.noRoom(lent)
    }

    @Operation(nonParallelGroup = "lane")
    fun take() {
        if (held.get() != TunnelPipe.NONE) return
        val lent = pipe.takeOutbound()
        if (lent <= TunnelPipe.NONE) return
        held.set(lent)
        laneHolds.set(true)
        // Back between the take and what says it: that is seen here, and later by the caller.
        if (back.get() != 0) underTheLane.incrementAndGet()
    }

    @Operation(nonParallelGroup = "lane")
    fun letGo() {
        val lent = held.getAndSet(TunnelPipe.NONE)
        if (lent != TunnelPipe.NONE) letGoOf(lent)
    }

    @Validate
    fun nothingOfTheBufferIsWithTheLane() {
        check(back.get() <= 1) { "answered ${back.get()} times" }
        check(underTheLane.get() == 0) { "the caller has its buffer while the lane has the bytes" }
        // A caller that is held up asked for its bytes: the pump answers that, whatever the peer does.
        check(
            back.get() == 1 || !caller.isCancelled || held.get() == TunnelPipe.NONE || wantedBack.get() == 1,
        ) { "waits, and asked nobody" }
        check(!asked.get() || back.get() == 1 || !caller.isCancelled || held.get() != TunnelPipe.NONE) { "waits for bytes that nobody has" }
    }
}

class RealGivenUpWriteModel : GivenUpWriteModel() {
    override fun letGoOf(lent: Long) {
        laneHolds.set(false)
        byteSegmentsOf(lent).close()
    }
}

class LaneThatReadsOnModel : GivenUpWriteModel() {
    override fun letGoOf(lent: Long) {
        byteSegmentsOf(lent).close()
        laneHolds.set(false)
    }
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

class GivenUpWriteLincheckTest {
    @Test
    fun aCallerThatGaveUpHasItsBufferOnlyOnceTheLaneLetGoOfIt() = options().check(RealGivenUpWriteModel::class.java)

    /** The lane has the piece in hand as its writer gives up, and only then has no room for it. */
    @Test
    fun aPieceGivenBackToAWriterThatGaveUpIsLetGoOf() = asItGivesUp(GivenUpWriteModel::giveBack).check(RealGivenUpWriteModel::class.java)

    /** The lane lets go of the piece as its writer goes to wait for that, and is called off: whoever saw it first, the writer comes back. */
    @Test
    fun aPieceLetGoOfAsItsWriterGoesToWaitIsNotWaitedForAgain() =
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(1_500)
            .addCustomScenario {
                parallel {
                    thread { actor(GivenUpWriteModel::write) }
                    // Called off after the piece was let go of, while its writer goes to wait. Called off before that is [asItGivesUp].
                    thread {
                        actor(GivenUpWriteModel::take)
                        actor(GivenUpWriteModel::letGo)
                        actor(GivenUpWriteModel::giveUp)
                    }
                }
            }.check(RealGivenUpWriteModel::class.java)

    /** The lane takes the piece and does [then] with it, while its writer gives up. */
    private fun asItGivesUp(then: KFunction<*>) =
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(3_000)
            .addCustomScenario {
                initial { actor(GivenUpWriteModel::write) }
                parallel {
                    thread {
                        actor(GivenUpWriteModel::take)
                        actor(then)
                    }
                    thread { actor(GivenUpWriteModel::giveUp) }
                }
            }

    @Test
    fun aLaneThatReadsOnIsCaught() {
        assertFailsWith<LincheckAssertionError> { asItGivesUp(GivenUpWriteModel::letGo).check(LaneThatReadsOnModel::class.java) }.let { }
    }
}
