package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.observe.Landed
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * An operation's caller, the connection's answer and the caller's cancel at once, over the real [Hand]: whatever the order, the caller goes on
 * once, with the one answer that landed, and only what gave that answer is told that it was first.
 *
 * [AsksAndLeavesModel] is the control: a caller that looks for an answer and then leaves itself. It must fail.
 */
internal abstract class HandModel {
    private val firsts = ConcurrentLinkedQueue<OpenAnswer>()
    private val got = ConcurrentLinkedQueue<OpenAnswer>()
    private val queuedAhead = AtomicInteger()
    private val waits = AtomicBoolean()

    protected abstract suspend fun taken(): OpenAnswer

    protected abstract fun land(
        answer: OpenAnswer,
        ahead: () -> Unit,
    ): Landed

    @Operation(runOnce = true)
    fun waits() {
        waits.set(true)
        val wait: suspend () -> OpenAnswer = ::taken
        wait.startCoroutine(
            object : Continuation<OpenAnswer> {
                override val context: CoroutineContext get() = EmptyCoroutineContext

                override fun resumeWith(result: Result<OpenAnswer>) {
                    got += result.getOrThrow()
                }
            },
        )
    }

    private fun answers(answer: OpenAnswer) {
        if (land(answer) { queuedAhead.incrementAndGet() } == Landed.First) firsts += answer
    }

    @Operation(runOnce = true)
    fun answered() = answers(OpenAnswer.Opened)

    @Operation(runOnce = true)
    fun cancelled() = answers(OpenAnswer.Cancelled)

    @Validate
    fun theCallerGoesOnOnceWithTheFirstAnswer() {
        check(firsts.size == 1) { "first: $firsts" }
        check(!waits.get() || got.toList() == firsts.toList()) { "the caller got $got, $firsts landed" }
        check(queuedAhead.get() == 1) { "ran ahead ${queuedAhead.get()} times" }
    }
}

internal class RealHandModel : HandModel() {
    private val hand = Hand<OpenAnswer>()

    override suspend fun taken(): OpenAnswer = suspendCoroutineUninterceptedOrReturn { hand.take(it) }

    override fun land(
        answer: OpenAnswer,
        ahead: () -> Unit,
    ): Landed = hand.answer(answer, ahead)
}

internal class AsksAndLeavesModel : HandModel() {
    private val answer = AtomicReference<List<OpenAnswer>>(emptyList())
    private val cell = WaiterCell()

    private suspend fun landed(): Unit =
        suspendCoroutineUninterceptedOrReturn {
            if (answer.get().isEmpty()) {
                cell.leave(it)
                COROUTINE_SUSPENDED
            } else {
                Unit
            }
        }

    override suspend fun taken(): OpenAnswer {
        landed()
        return answer.get().first()
    }

    override fun land(
        answer: OpenAnswer,
        ahead: () -> Unit,
    ): Landed {
        if (!this.answer.compareAndSet(emptyList(), listOf(answer))) return Landed.Late
        ahead()
        cell.resumeWaiting()
        return Landed.First
    }
}

/**
 * A caller that parks in a [WaiterCell] and two that settle: whatever the order it goes on, once.
 *
 * [AsksAndLeavesModel] is the control of this one too: it leaves the caller in the cell without looking again.
 */
internal class WaiterCellModel {
    private val cell = WaiterCell()
    private val settled = AtomicBoolean()
    private val waits = AtomicInteger()
    private val resumed = AtomicInteger()

    private suspend fun parked(): Unit = suspendCoroutineUninterceptedOrReturn { cell.park(it) { settled.get() } }

    @Operation(runOnce = true)
    fun waits() {
        waits.incrementAndGet()
        val wait: suspend () -> Unit = ::parked
        wait.startCoroutine(
            object : Continuation<Unit> {
                override val context: CoroutineContext get() = EmptyCoroutineContext

                override fun resumeWith(result: Result<Unit>) {
                    resumed.incrementAndGet()
                }
            },
        )
    }

    @Operation
    fun settles() {
        settled.set(true)
        cell.resumeWaiting()
    }

    @Validate
    fun theCallerGoesOnOnce() = check(resumed.get() == waits.get()) { "resumed ${resumed.get()} times" }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(LincheckBudget.scaled(3_000))
        .addCustomScenario {
            parallel {
                thread { actor(HandModel::waits) }
                thread { actor(HandModel::answered) }
                thread { actor(HandModel::cancelled) }
            }
        }

class HandLincheckTest {
    @Test
    fun theCallerGoesOnWithTheAnswerThatLanded() = options().check(RealHandModel::class.java)

    @Test
    fun aParkedCallerIsResumedOnce() =
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
            .addCustomScenario {
                parallel {
                    thread { actor(WaiterCellModel::waits) }
                    thread { actor(WaiterCellModel::settles) }
                    thread { actor(WaiterCellModel::settles) }
                }
            }.check(WaiterCellModel::class.java)
}

class AsksAndLeavesLincheckTest {
    @Test
    fun aCallerThatNobodyResumesIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(AsksAndLeavesModel::class.java) }.let { }
    }
}
