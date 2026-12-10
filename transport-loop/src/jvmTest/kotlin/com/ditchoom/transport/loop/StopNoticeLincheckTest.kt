package com.ditchoom.transport.loop

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * [StopNotice] model checked as a seat drives it: a caller waits on a side (and, once the loop has stopped, its arm
 * task is handed straight back, so the caller's own thread reports the stop), the loop stops and reports it, and a
 * second queued task reports it again from a third thread. [Validate] checks: no wait ended Closed before the owner
 * heard, the owner heard once, and once the loop has stopped no waiter is left waiting.
 *
 * Four controls MUST fail; if one passes, its check no longer reaches what it guards: [ShutThenTell] (the order this
 * replaced: the waits end, then the owner hears), [LoserShuts] (a report that lost the race ends the waits while the
 * winner is still telling the owner), [WinnerNeverShuts] (stranded) and [TellsEveryReport] (no once: heard twice).
 */
abstract class StopNoticeModel {
    private val ownerHeard = AtomicBoolean()
    private val heardTwice = AtomicInteger()
    private val wokenBeforeHeard = AtomicInteger()
    private val nextWaiter = AtomicInteger()

    @Volatile
    private var loopStopped = false

    private val side =
        ReadinessWait<Int> { _, readiness ->
            if (readiness == Readiness.Closed && !ownerHeard.get()) wokenBeforeHeard.incrementAndGet()
        }

    private val notice: Notice =
        notice({ if (!ownerHeard.compareAndSet(false, true)) heardTwice.incrementAndGet() }, side)

    /** The cell under check: [StopNotice], or a control's broken copy. */
    internal open fun notice(
        owner: () -> Unit,
        side: ReadinessWait<Int>,
    ): Notice = RealNotice(StopNotice({ _: Unit -> owner() }, side))

    @Operation(nonParallelGroup = WAITER)
    fun waitOnTheSide() {
        if (side.now is WaitState.Waiting) return
        // A task queued on a loop that has stopped is handed back on the queuing thread: the seat hears the stop here.
        if (side.begin(nextWaiter.getAndIncrement()) == Began.MustArm && loopStopped) notice.stopped()
    }

    @Operation(nonParallelGroup = STOPPER)
    fun loopStops() {
        loopStopped = true
        notice.stopped()
    }

    @Operation(nonParallelGroup = QUEUED)
    fun queuedTaskHandedBack() = notice.stopped()

    @Validate
    fun noWaitEndedBeforeTheOwnerHeardHeardOnceNoneStranded() {
        check(wokenBeforeHeard.get() == 0) { "a wait ended Closed before the owner heard the loop stopped" }
        check(heardTwice.get() == 0) { "the owner heard the stop twice" }
        if (loopStopped) check(side.now !is WaitState.Waiting) { "a waiter still waits on a stopped loop: stranded" }
    }
}

private const val WAITER = "waiter"
private const val STOPPER = "stopper"
private const val QUEUED = "queued"

class StopNoticeHonestModel : StopNoticeModel()

class ShutThenTell : StopNoticeModel() {
    override fun notice(
        owner: () -> Unit,
        side: ReadinessWait<Int>,
    ): Notice = BrokenNotice(owner, side, NoticeMutation.ShutThenTell)
}

class LoserShuts : StopNoticeModel() {
    override fun notice(
        owner: () -> Unit,
        side: ReadinessWait<Int>,
    ): Notice = BrokenNotice(owner, side, NoticeMutation.LoserShuts)
}

class WinnerNeverShuts : StopNoticeModel() {
    override fun notice(
        owner: () -> Unit,
        side: ReadinessWait<Int>,
    ): Notice = BrokenNotice(owner, side, NoticeMutation.WinnerNeverShuts)
}

class TellsEveryReport : StopNoticeModel() {
    override fun notice(
        owner: () -> Unit,
        side: ReadinessWait<Int>,
    ): Notice = BrokenNotice(owner, side, NoticeMutation.TellsEveryReport)
}

/** A seat's stop notice, as the model drives it. */
internal fun interface Notice {
    fun stopped()
}

private class RealNotice(
    private val notice: StopNotice<Unit>,
) : Notice {
    override fun stopped() = notice.stopped(Unit)
}

private enum class NoticeMutation { ShutThenTell, LoserShuts, WinnerNeverShuts, TellsEveryReport }

/** [StopNotice] with one [NoticeMutation]: a control's cell, which MUST fail its check. */
private class BrokenNotice(
    private val owner: () -> Unit,
    private val side: ReadinessWait<Int>,
    private val mutation: NoticeMutation,
) : Notice {
    private val heard = AtomicReference(false)

    override fun stopped() {
        when (mutation) {
            NoticeMutation.ShutThenTell -> {
                side.shut()
                if (heard.compareAndSet(false, true)) owner()
            }
            NoticeMutation.LoserShuts -> {
                if (heard.compareAndSet(false, true)) owner()
                side.shut()
            }
            NoticeMutation.WinnerNeverShuts -> if (heard.compareAndSet(false, true)) owner()
            NoticeMutation.TellsEveryReport -> {
                owner()
                side.shut()
            }
        }
    }
}

private fun noticeOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(LincheckBudget.scaled(5000))
        .addCustomScenario {
            parallel {
                thread {
                    actor(StopNoticeModel::waitOnTheSide)
                    actor(StopNoticeModel::waitOnTheSide)
                }
                thread { actor(StopNoticeModel::loopStops) }
                thread { actor(StopNoticeModel::queuedTaskHandedBack) }
            }
        }.addCustomScenario {
            parallel {
                thread { actor(StopNoticeModel::waitOnTheSide) }
                thread { actor(StopNoticeModel::loopStops) }
            }
        }

class StopNoticeLincheckTest {
    @Test
    fun theOwnerHearsOnceBeforeAnyWaitEndsAndNoWaiterIsStranded() {
        noticeOptions().check(StopNoticeHonestModel::class.java)
    }

    @Test
    fun endingTheWaitsBeforeTellingTheOwnerWakesAWaiterFirst() {
        val failure = assertFailsWith<LincheckAssertionError> { noticeOptions().check(ShutThenTell::class.java) }
        assertContains(failure.message.orEmpty(), "before the owner heard")
    }

    @Test
    fun aLosingReportThatEndsTheWaitsWakesAWaiterBeforeTheWinnerTold() {
        val failure = assertFailsWith<LincheckAssertionError> { noticeOptions().check(LoserShuts::class.java) }
        assertContains(failure.message.orEmpty(), "before the owner heard")
    }

    @Test
    fun aNoticeThatNeverEndsTheWaitsStrandsTheWaiter() {
        val failure = assertFailsWith<LincheckAssertionError> { noticeOptions().check(WinnerNeverShuts::class.java) }
        assertContains(failure.message.orEmpty(), "stranded")
    }

    @Test
    fun withoutOnceTheOwnerHearsEveryReport() {
        val failure = assertFailsWith<LincheckAssertionError> { noticeOptions().check(TellsEveryReport::class.java) }
        assertContains(failure.message.orEmpty(), "heard the stop twice")
    }
}
