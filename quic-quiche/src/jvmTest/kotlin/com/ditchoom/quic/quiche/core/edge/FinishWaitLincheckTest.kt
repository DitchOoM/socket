package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.StreamRoom
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.testing.HandClock
import kotlinx.coroutines.DisposableHandle
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * The real [SenderGate], [StreamOutbox] and [OutboxFeed] under every interleaving of a sender that waits for our FIN (the
 * holder of the gate, waiting again once a wait left), the loop that runs the feed, takes the FIN, fires the deadline it
 * armed or ends the connection, the cancellation of the caller's job, and a reset from any thread. The audit after each:
 * every wait that left the gate was answered exactly once (resumed, or answered at once as it was published) and has its
 * watch let go as often as it was answered, and a wait the gate still holds was resumed never; the deadline the loop holds
 * is the one of the wait the gate holds, and when it is not, the loop has a run handed to it that will make it so, so
 * nothing stays armed after an outcome.
 */
@Param(name = "bound", gen = IntGen::class, conf = "0:1")
abstract class FinishWaitModel(
    private val control: Control,
) {
    /** What the model is made to get wrong, to show it sees it; [None] is the real code. */
    enum class Control { None, CancelsWithoutTheGate, NeverTellsTheLoop }

    private class Caller : Continuation<StreamRoom> {
        val resumed = AtomicInteger()
        val cancelled = AtomicInteger()
        override val context = EmptyCoroutineContext

        override fun resumeWith(result: Result<StreamRoom>) {
            resumed.incrementAndGet()
            if (result.isFailure) cancelled.incrementAndGet()
        }
    }

    private class Watch : DisposableHandle {
        val let = AtomicInteger()

        override fun dispose() {
            let.incrementAndGet()
        }
    }

    private class Parked(
        val waiting: OutboxSender.Waiting,
        val caller: Caller,
        val watch: Watch,
        val direct: AtomicInteger,
    )

    private inner class Host : OutboxHost {
        val handed = AtomicInteger()
        val armed = AtomicInteger()
        val released = AtomicInteger()
        val pending = AtomicInteger()
        val armedFor = AtomicReference<OutboxSender?>(null)
        override val sentInline = InlineRun()
        override val bufferFactory: BufferFactory = leakedMemory()

        override val book = SendBook()

        override fun closePoint(): ClosePoint = ClosePoint.Before

        override fun end(): EdgeEnd = EdgeEnd.Open

        // The control: a host that hands the loop its feed once and never again.
        override fun handToLoop(work: ConnWork) {
            if (control != Control.NeverTellsTheLoop || handed.getAndIncrement() == 0) pending.incrementAndGet()
        }

        /** The loop picks up a feed it was handed; false when it was handed none, so there is no run for it to make. */
        fun picksUp(): Boolean {
            while (true) {
                val now = pending.get()
                if (now == 0) return false
                if (pending.compareAndSet(now, now - 1)) return true
            }
        }

        override fun letWaitGo(lease: Lease): Lease {
            released.incrementAndGet()
            armedFor.set(null)
            return Lease.None
        }

        override fun letWaitAbandon(lease: Lease): Lease = letWaitGo(lease)
    }

    private val host = Host()
    private val gate = SenderGate(HandClock().clocks())
    private val outbox = StreamOutbox(host, QuicStreamId(0), gate)
    private val feed = OutboxFeed(outbox, host)
    private val parked = ArrayList<Parked>()
    private val latest = AtomicReference<Parked?>(null)
    private val first = AtomicReference<Parked?>(null)

    init {
        outbox.finishAsked()
        gate.claim()
    }

    @Operation(nonParallelGroup = "sender")
    fun parks(
        @Param(name = "bound") bound: Int,
    ) {
        // Only the holder waits, and it waits once at a time.
        if (gate.now() !== OutboxSender.Sending) return
        val caller = Caller()
        val watch = Watch()
        val waiting =
            OutboxSender.Waiting(
                caller,
                OutboxWants.FinTaken,
                if (bound ==
                    0
                ) {
                    Duration.INFINITE
                } else {
                    1.hours
                },
                outbox.nextWait(),
                watch,
                Duration.INFINITE,
            )
        val wait = Parked(waiting, caller, watch, AtomicInteger())
        parked.add(wait)
        latest.set(wait)
        first.compareAndSet(null, wait)
        if (gate.published(outbox, waiting, true) !== COROUTINE_SUSPENDED) wait.direct.incrementAndGet()
    }

    /** The loop runs the feed it was handed. */
    @Operation(nonParallelGroup = "loop")
    fun runs() {
        if (host.picksUp()) run()
    }

    /** The loop runs the feed it was handed, and quiche takes our FIN in that run. */
    @Operation(nonParallelGroup = "loop")
    fun takesFin() {
        if (host.picksUp()) run(takesFin = true)
    }

    /** The stream's writer wakes the loop without a hand-off, and quiche takes our FIN there; no run of the feed follows. */
    @Operation(nonParallelGroup = "loop")
    fun takesFinOnRetry() {
        takeFin()
        feed.leaseSettled()
    }

    @Operation(nonParallelGroup = "loop")
    fun deadlineFires() {
        if (host.armed.get() > host.released.get()) feed.expired()
    }

    @Operation(nonParallelGroup = "loop")
    fun end() = feed.connectionEnded(ConnEnd.Released)

    @Operation(nonParallelGroup = "canceller")
    fun cancels() {
        cancel(latest.get() ?: return)
    }

    @Operation(nonParallelGroup = "canceller")
    fun cancelsTheFirst() {
        cancel(first.get() ?: return)
    }

    @Operation(nonParallelGroup = "other")
    fun resets() = outbox.resetHere()

    private fun cancel(wait: Parked) {
        if (control == Control.CancelsWithoutTheGate) wait.waiting.cancelled() else gate.cancelledAt(outbox, wait.waiting.epoch)
    }

    /** The loop's run: the feed picked up, then the deadline of the wait the gate holds armed, and that of one that left let go. */
    private fun takeFin() {
        if (outbox.loopEnters() == GateEntry.In) {
            outbox.finTaken()
            outbox.loopLeaves()
        }
    }

    private fun run(takesFin: Boolean = false) {
        outbox.fed()
        if (takesFin) takeFin()
        feed.reconcile { bound ->
            host.armed.incrementAndGet()
            check(bound.isFinite()) { "an unbounded wait was armed" }
            host.armedFor.set(gate.now())
            Lease.None
        }
    }

    @Validate
    fun validate() {
        for (wait in parked) {
            val answers = wait.caller.resumed.get() + wait.direct.get()
            val holdsIt = gate.now() === wait.waiting
            check(
                answers == if (holdsIt) 0 else 1,
            ) { "a wait the gate ${if (holdsIt) "still has" else "left"} was answered $answers times" }
            check(wait.watch.let.get() == answers) { "the watch was let go ${wait.watch.let.get()} times for $answers answers" }
            check(wait.caller.cancelled.get() <= 1) { "a wait was cancelled more than once" }
        }
        val armed = host.armed.get()
        val released = host.released.get()
        check(released <= armed) { "$released deadlines let go for $armed armed" }
        check(armed - released <= 1) { "${armed - released} deadlines are armed at once" }
        val holding = gate.now()
        val wanted = holding is OutboxSender.Waiting && holding.bound.isFinite()
        val consistent =
            if (armed == released) !wanted else host.armedFor.get() === holding
        val pending = host.pending.get() > 0
        check(consistent || pending) {
            "a deadline is ${if (armed == released) "missing for" else "left armed beside"} ${gate.now()} with no run handed to the loop"
        }
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(FinishWaitSpec::class.java)
            .addCustomScenario {
                parallel {
                    thread {
                        actor(FinishWaitModel::parks, 1)
                        actor(FinishWaitModel::parks, 1)
                    }
                    thread {
                        actor(FinishWaitModel::runs)
                        actor(FinishWaitModel::deadlineFires)
                        actor(FinishWaitModel::takesFinOnRetry)
                    }
                    thread {
                        actor(FinishWaitModel::cancels)
                        actor(FinishWaitModel::cancelsTheFirst)
                    }
                }
            }.addCustomScenario {
                parallel {
                    thread {
                        actor(FinishWaitModel::parks, 1)
                        actor(FinishWaitModel::parks, 0)
                    }
                    thread {
                        actor(FinishWaitModel::runs)
                        actor(FinishWaitModel::deadlineFires)
                        actor(FinishWaitModel::end)
                    }
                    thread {
                        actor(FinishWaitModel::resets)
                        actor(FinishWaitModel::cancels)
                    }
                }
            }.addCustomScenario {
                parallel {
                    thread {
                        actor(FinishWaitModel::parks, 1)
                        actor(FinishWaitModel::parks, 1)
                    }
                    thread {
                        actor(FinishWaitModel::takesFin)
                        actor(FinishWaitModel::runs)
                        actor(FinishWaitModel::takesFinOnRetry)
                    }
                    thread {
                        actor(FinishWaitModel::cancels)
                        actor(FinishWaitModel::resets)
                    }
                }
            }.addCustomScenario {
                parallel {
                    thread {
                        actor(FinishWaitModel::parks, 1)
                        actor(FinishWaitModel::parks, 1)
                    }
                    thread {
                        actor(FinishWaitModel::runs)
                        actor(FinishWaitModel::takesFin)
                        actor(FinishWaitModel::deadlineFires)
                    }
                    thread {
                        actor(FinishWaitModel::resets)
                        actor(FinishWaitModel::cancelsTheFirst)
                    }
                }
            }.threads(3)
            .actorsPerThread(3)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(100))
            .invocationsPerIteration(LincheckBudget.scaled(5_000))
}

class FinishWaitSpec {
    fun parks(bound: Int) = Unit

    fun runs() = Unit

    fun takesFin() = Unit

    fun takesFinOnRetry() = Unit

    fun deadlineFires() = Unit

    fun end() = Unit

    fun cancels() = Unit

    fun cancelsTheFirst() = Unit

    fun resets() = Unit
}

@Param(name = "bound", gen = IntGen::class, conf = "0:1")
class FinishWaitLincheckTest : FinishWaitModel(Control.None) {
    @Test
    fun aWaitIsAnsweredOnceWhicheverOfTheLoopTheDeadlineAndTheCancellationComesFirstAndNothingStaysArmed() {
        options().check(this::class)
    }
}

/** The control: a cancellation that resumes without winning the wait off the gate resumes it twice when an answer came first. The model must catch it. */
@Param(name = "bound", gen = IntGen::class, conf = "0:1")
class FinishWaitCancelsWithoutTheGateLincheckTest : FinishWaitModel(Control.CancelsWithoutTheGate) {
    @Test
    fun theModelCatchesACancellationThatDoesNotTakeTheWaitOffTheGate() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

/** The control: a loop that is never handed a run after the first leaves the deadline of a wait that left armed. The model must catch it. */
@Param(name = "bound", gen = IntGen::class, conf = "0:1")
class FinishWaitNeverTellsTheLoopLincheckTest : FinishWaitModel(Control.NeverTellsTheLoop) {
    @Test
    fun theModelCatchesAWaitThatLeavesItsDeadlineArmedBecauseTheLoopWasNeverTold() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}
