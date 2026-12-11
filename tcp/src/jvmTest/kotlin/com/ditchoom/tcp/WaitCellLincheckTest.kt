package com.ditchoom.tcp

import kotlinx.coroutines.DisposableHandle
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * [WaitCell] model checked: the awaited thing's completion, the bound's expiry and the caller's cancel race each other and
 * the starter, which attaches the two handles it armed one after the other. [Validate] checks, once everything ran: the wait
 * was answered at most once (and exactly once by whoever took it), and every handle the starter attached that the winner
 * does not need was let go: the bound unless it was what fired, the completion watch unless the completion was what answered, both on a cancel.
 *
 * [LostAttach] is the control: an attach that never looks whether an answer came first, so a handle published after the
 * answer's disposal read is never disposed. It MUST fail; if it passes, this check no longer reaches that hand-off.
 */
abstract class WaitCellModel {
    private val answers = AtomicInteger()
    private val boundDisposals = AtomicInteger()
    private val completionDisposals = AtomicInteger()

    @Volatile
    private var attached = false

    private val bound = DisposableHandle { boundDisposals.incrementAndGet() }
    private val watch = DisposableHandle { completionDisposals.incrementAndGet() }

    protected abstract fun attachLooksAtTheAnswer(): Boolean

    private val cell =
        object : WaitCell() {
            override fun answerCompleted() {
                answers.incrementAndGet()
            }

            override fun answerExpired() {
                answers.incrementAndGet()
            }

            override fun answeredBeforeAttach(): Boolean = attachLooksAtTheAnswer() && super.answeredBeforeAttach()
        }

    @Operation(nonParallelGroup = "starter")
    fun start() {
        if (attached) return
        cell.attachBound(bound)
        cell.attachCompletion(watch)
        attached = true
    }

    @Operation
    fun complete() = cell.completed()

    @Operation
    fun expire() = cell.expired()

    @Operation
    fun cancel() = cell.cancelled()

    @Validate
    fun answeredOnceAndLosersLetGo() {
        val state = cell.phase()
        check(answers.get() <= 1) { "answered ${answers.get()} times" }
        if (state == WaitCell.WAITING || !attached) return
        val answered = if (state == WaitCell.CANCELLED) 0 else 1
        check(answers.get() == answered) { "state $state but ${answers.get()} answers" }
        if (state != WaitCell.EXPIRED) check(boundDisposals.get() >= 1) { "state $state: the bound was never let go (leaked)" }
        if (state !=
            WaitCell.COMPLETED
        ) {
            check(completionDisposals.get() >= 1) { "state $state: the completion watch was never let go (leaked)" }
        }
    }
}

class HonestWaitCell : WaitCellModel() {
    override fun attachLooksAtTheAnswer() = true
}

class LostAttach : WaitCellModel() {
    override fun attachLooksAtTheAnswer() = false
}

private fun options(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread { actor(WaitCellModel::start) }
                thread { actor(WaitCellModel::complete) }
                thread { actor(WaitCellModel::expire) }
                thread { actor(WaitCellModel::cancel) }
            }
        }.addCustomScenario {
            parallel {
                thread { actor(WaitCellModel::start) }
                thread {
                    actor(WaitCellModel::expire)
                    actor(WaitCellModel::complete)
                }
                thread { actor(WaitCellModel::cancel) }
            }
        }

class WaitCellLincheckTest {
    @Test
    fun exactlyOneOfCompletionDeadlineAndCancelAnswersAndTheOthersAreLetGo() {
        options().check(HonestWaitCell::class.java)
    }

    @Test
    fun anAttachThatIgnoresAnEarlierAnswerLeaksItsHandle() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(LostAttach::class.java) }
        assertContains(failure.message.orEmpty(), "leaked")
    }
}
