package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.managed
import com.ditchoom.socket.quic.LincheckBudget
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.StreamRoom
import com.ditchoom.socket.quic.core.stream.WriteEnd
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** How a model's sender parks for room: as production does, or without looking again once parked. */
enum class SenderParks { AndLooksAgain, AndLooksNoMore }

/** How a model's loop uncounts the bytes it takes. */
enum class LoopUncounts { Once, Twice }

/**
 * A stream with nothing queued on a connection whose other, stuck streams hold all it admits and whose process total is
 * full, under every interleaving of its sender, which queues what it may and waits for room, the loop, which takes the
 * stuck streams' bytes, and a reset. The real [StreamOutbox], [SenderGate], [SendBudget] and its line. After it: the
 * sender that waited was woken once the others' bytes left, and the budget counts exactly the stuck streams' bytes.
 */
abstract class SendBudgetModel(
    private val parks: SenderParks = SenderParks.AndLooksAgain,
    private val uncounts: LoopUncounts = LoopUncounts.Once,
) {
    private val total = SendTotal { 1_000_000L }.also { it.claim(2_000_000L) }
    private val budget = SendBudget(total)
    private val host = TestOutboxHost(budget = budget)
    private val gate = SenderGate()
    private val outbox = StreamOutbox(host, QuicStreamId(0L), gate)
    private val waits = AtomicInteger()
    private val woken = AtomicInteger()
    private val stuckGone =
        java.util.concurrent.atomic
            .AtomicBoolean(false)

    init {
        // The stuck streams' bytes, charged as their loop did: the connection is tight with no headroom.
        budget.charged(STUCK, fresh = true)
    }

    @Operation(nonParallelGroup = "sender")
    fun queue() {
        if (waits.get() != woken.get()) return
        outbox.queue(BYTES, 0, WriteEnd.More)
    }

    @Operation(nonParallelGroup = "sender")
    fun waitForRoom() {
        if (waits.get() != woken.get()) return
        if (gate.claim() == SenderClaim.Busy) return
        waits.incrementAndGet()
        val wait: suspend () -> StreamRoom = { parked() }
        wait.startCoroutine(
            Continuation(EmptyCoroutineContext) {
                gate.release()
                woken.incrementAndGet()
            },
        )
    }

    private suspend fun parked(): StreamRoom =
        when (parks) {
            SenderParks.AndLooksAgain -> outbox.awaitRoom(WritePolicy.UntilClosed)
            SenderParks.AndLooksNoMore ->
                when (val now = outbox.ready(OutboxWants.Room)) {
                    is OutboxReadiness.Now -> now.room
                    is OutboxReadiness.NotYet -> suspendCancellableCoroutine { gate.park(OutboxSender.Waiting(it, OutboxWants.Room)) }
                }
        }

    @Operation(nonParallelGroup = "loop")
    fun loopTakes() {
        if (outbox.loopEnters() == GateEntry.Closed) return
        val waiting = outbox.headPiece()
        if (waiting > 0) outbox.handed(waiting)
        if (uncounts == LoopUncounts.Twice) budget.took(waiting, drained = false)
        outbox.headPiece()
        outbox.loopLeaves()
    }

    /** The stuck streams' peer reads: their bytes leave. */
    @Operation(nonParallelGroup = "loop")
    fun stuckLeave() {
        if (stuckGone.compareAndSet(false, true)) budget.took(STUCK, drained = true)
    }

    /** In no group: a reset in every scenario would wake every sender, and hide the wake the budget owes. */
    @Operation(runOnce = true)
    fun reset() = outbox.resetHere()

    @Validate
    fun validate() {
        stuckLeave()
        repeat(4) { loopTakes() }
        check(waits.get() == woken.get()) { "a sender that waits to start was not woken once the stuck streams' bytes left" }
        outbox.letGo()
        check(budget.used() == 0) { "the budget counts ${budget.used()}, not none" }
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(SendBudgetSpec::class.java)
            .threads(2)
            .actorsPerThread(3)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(30))
            .invocationsPerIteration(LincheckBudget.scaled(2_000))

    private companion object {
        const val STUCK = 100_000
        const val START = 3_000
        val BYTES = BufferFactory.managed().wrap(ByteArray(START))
    }
}

class SendBudgetLincheckTest : SendBudgetModel() {
    @Test
    fun aSenderThatWaitsToStartIsWokenAndEveryByteIsUncountedOnce() = options().check(this::class)
}

/** The control: a sender that parks without looking again. The model must catch the wake it lost. */
class SendBudgetLostWakeupLincheckTest : SendBudgetModel(parks = SenderParks.AndLooksNoMore) {
    @Test
    fun theModelCatchesALostWakeUp() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

/** The control: a loop that uncounts what it took twice. The model must catch it. */
class SendBudgetUncountedTwiceLincheckTest : SendBudgetModel(uncounts = LoopUncounts.Twice) {
    @Test
    fun theModelCatchesBytesUncountedTwice() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

class SendBudgetSpec {
    fun queue() = Unit

    fun waitForRoom() = Unit

    fun loopTakes() = Unit

    fun stuckLeave() = Unit

    fun reset() = Unit
}
