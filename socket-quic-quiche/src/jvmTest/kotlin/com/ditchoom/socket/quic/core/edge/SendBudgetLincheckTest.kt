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
 * A stream whose connection's budget other, stuck streams spent, under every interleaving of its sender, which queues
 * what it may and waits for room, the loop, and a reset. The real [StreamOutbox], [SenderGate] and [SendBudget]. After
 * it: the sender that waited was woken by its own bytes leaving, and the budget counts exactly the stuck streams' bytes.
 */
abstract class SendBudgetModel(
    reserve: Int,
    private val parks: SenderParks = SenderParks.AndLooksAgain,
    private val uncounts: LoopUncounts = LoopUncounts.Once,
) {
    // Counted after the stream queued its first bytes: whatever the reserve, it has some to send.
    private val budget = SendBudget(most = STUCK, reserve = reserve)
    private val host = TestOutboxHost(budget = budget)
    private val gate = SenderGate()
    private val outbox = StreamOutbox(host, QuicStreamId(0L), gate)
    private val waits = AtomicInteger()
    private val woken = AtomicInteger()

    init {
        outbox.queue(BYTES, 0, WriteEnd.More)
        budget.queued(STUCK)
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
        if (uncounts == LoopUncounts.Twice) budget.gone(waiting)
        outbox.headPiece()
        outbox.loopLeaves()
    }

    /** In no group: a reset in every scenario would wake every sender, and hide the wake the budget owes. */
    @Operation(runOnce = true)
    fun reset() = outbox.resetHere()

    @Validate
    fun validate() {
        repeat(4) { loopTakes() }
        check(waits.get() == woken.get()) { "a sender that waits for room was not woken by its own bytes leaving" }
        outbox.letGo()
        check(budget.used() == STUCK) { "the budget counts ${budget.used()}, not the stuck streams' $STUCK" }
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

class SendBudgetLincheckTest : SendBudgetModel(reserve = SEND_RESERVE) {
    @Test
    fun aSenderThatWaitsIsWokenAndEveryByteIsUncountedOnce() = options().check(this::class)
}

/** The control: no reserve, so a stream waits for bytes other, stuck streams hold. The model must catch it. */
class SendBudgetWithoutReserveLincheckTest : SendBudgetModel(reserve = 0) {
    @Test
    fun theModelCatchesAStreamStarvedByStuckOnes() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

/** The control: a sender that parks without looking again. The model must catch the wake it lost. */
class SendBudgetLostWakeupLincheckTest : SendBudgetModel(reserve = SEND_RESERVE, parks = SenderParks.AndLooksNoMore) {
    @Test
    fun theModelCatchesALostWakeUp() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

/** The control: a loop that uncounts what it took twice. The model must catch it. */
class SendBudgetUncountedTwiceLincheckTest : SendBudgetModel(reserve = SEND_RESERVE, uncounts = LoopUncounts.Twice) {
    @Test
    fun theModelCatchesBytesUncountedTwice() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

class SendBudgetSpec {
    fun queue() = Unit

    fun waitForRoom() = Unit

    fun loopTakes() = Unit

    fun reset() = Unit
}
