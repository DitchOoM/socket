package com.ditchoom.sansio

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A queued operation's cancel against the lane that takes it, model checked: against a link that runs it, an offline pass that asks
 * it, the store's answer and the session's end, in every interleaving. [verdict] says what became of the one operation once all
 * threads are done, and throws when it is a thing no order allows: cancelled and run, released twice or never, ended and cancelled.
 *
 * [CheckThenCancelModel] is the control: a cancel that looks at the place and then takes it with a plain store. It MUST fail.
 */
abstract class QueuedCancelModel {
    protected val woken = AtomicBoolean()
    private val runs = AtomicInteger()
    private val ends = AtomicInteger()
    private val releases = AtomicInteger()
    private val tellings = AtomicInteger()
    private val cancels = AtomicInteger()
    private val usedAfterRelease = AtomicBoolean()

    protected val op =
        object : Op() {
            override fun save(into: CallBuilder) = Unit

            override val sendBytes: ByteCount get() = 7.bytes

            override fun offline(now: Nanos): Due {
                // The bytes are read from the first line to the last of what a pass asks.
                if (releases.get() != 0) usedAfterRelease.set(true)
                append()
                if (releases.get() != 0) usedAfterRelease.set(true)
                return Due.Never
            }

            override fun run(now: Nanos) {
                runs.incrementAndGet()
            }

            override fun settled(outcome: OpResult) = Unit

            override fun ended(end: Failure) {
                ends.incrementAndGet()
            }

            override fun cancelled(now: Nanos) {
                tellings.incrementAndGet()
            }

            override fun released() {
                releases.incrementAndGet()
            }
        }

    protected open fun append() = Unit

    protected abstract fun cancelIt(): QueuedCancel

    protected abstract fun linkTurn()

    protected abstract fun offlinePass()

    protected abstract fun sweepIt()

    /** The bytes still counted as waiting for a link. */
    protected open fun stillWaiting(): Long = 0

    @Operation
    fun cancel() {
        if (cancelIt() == QueuedCancel.Cancelled) cancels.incrementAndGet()
    }

    @Operation(nonParallelGroup = "lane")
    fun turn() = linkTurn()

    @Operation(nonParallelGroup = "lane")
    fun pass() = offlinePass()

    @Operation(nonParallelGroup = "lane")
    fun end() = sweepIt()

    @Operation
    open fun answer() = Unit

    /** After all threads: one more turn if one was asked for, the end, and what became of the operation. */
    @Operation(nonParallelGroup = "lane")
    fun verdict(): String {
        if (woken.getAndSet(false)) linkTurn()
        sweepIt()
        val won = cancels.get()
        check(won <= 1) { "cancelled $won times" }
        check(runs.get() + won <= 1) { "cancelled and run on a link" }
        check(tellings.get() == won) { "cancelled $won, told ${tellings.get()}" }
        check(ends.get() + won == 1) { "ended ${ends.get()}, cancelled $won" }
        check(releases.get() == 1) { "released ${releases.get()} times" }
        check(!usedAfterRelease.get()) { "asked with its memory given back" }
        check(stillWaiting() == 0L) { "${stillWaiting()} bytes wait with nothing queued" }
        return "one answer"
    }
}

class QueuedCancelTableModel : QueuedCancelModel() {
    private val table = InFlightTable(1, Interleave.None)
    private val wake = LaneWake { woken.set(true) }
    private val seq = table.reserve(op).also { check(table.submit(it, wake) == Submit.Queued) }
    private val place = AtomicInteger(-1)

    override fun append() = place.set(table.storing(seq).raw.toInt())

    override fun cancelIt(): QueuedCancel = table.cancelQueued(seq, wake)

    override fun linkTurn() = table.drain(Nanos(0))

    override fun offlinePass() = table.offline(Nanos(0), table.ready())

    override fun sweepIt() = table.sweep(End.WeFinished, Nanos(0))

    override fun stillWaiting(): Long = table.waitingBytes

    override fun answer() {
        val open = place.get()
        if (open >= 0) table.stored(StorePlace(open.toLong()), Settlement.Done, wake)
    }
}

/** The control: read, then a plain store, so a lane that took the place in between is overruled. */
class CheckThenCancelModel : QueuedCancelModel() {
    private val word = AtomicInteger(QUEUED)

    override fun cancelIt(): QueuedCancel {
        if (word.get() != QUEUED) return QueuedCancel.LaneWasFaster
        word.set(CANCELLED)
        op.released()
        woken.set(true)
        return QueuedCancel.Cancelled
    }

    override fun linkTurn() {
        if (word.compareAndSet(QUEUED, RAN)) op.run(Nanos(0))
    }

    override fun offlinePass() = Unit

    override fun sweepIt() {
        when (word.getAndSet(FREE)) {
            CANCELLED -> op.cancelled(Nanos(0))
            FREE -> Unit
            else -> {
                op.released()
                op.ended(End.WeFinished)
            }
        }
    }

    private companion object {
        const val FREE = 0
        const val QUEUED = 1
        const val RAN = 2
        const val CANCELLED = 3
    }
}

private fun options(): ModelCheckingOptions = ModelCheckingOptions().iterations(0).invocationsPerIteration(10_000)

private fun againstALink() =
    options().addCustomScenario {
        parallel {
            thread { actor(QueuedCancelModel::turn) }
            thread { actor(QueuedCancelModel::cancel) }
        }
        post { actor(QueuedCancelModel::verdict) }
    }

private fun againstAPassThenALink() =
    options().addCustomScenario {
        parallel {
            thread {
                actor(QueuedCancelModel::pass)
                actor(QueuedCancelModel::turn)
            }
            thread { actor(QueuedCancelModel::cancel) }
        }
        post { actor(QueuedCancelModel::verdict) }
    }

private fun againstTheStoresAnswer() =
    options().addCustomScenario {
        initial { actor(QueuedCancelModel::pass) }
        parallel {
            thread { actor(QueuedCancelModel::pass) }
            thread { actor(QueuedCancelModel::cancel) }
            thread { actor(QueuedCancelModel::answer) }
        }
        post { actor(QueuedCancelModel::verdict) }
    }

private fun againstTheEnd() =
    options().addCustomScenario {
        initial { actor(QueuedCancelModel::pass) }
        parallel {
            thread { actor(QueuedCancelModel::end) }
            thread { actor(QueuedCancelModel::cancel) }
            thread { actor(QueuedCancelModel::cancel) }
        }
        post { actor(QueuedCancelModel::verdict) }
    }

class QueuedCancelLincheckTest {
    @Test
    fun aCancelAndALinkDecideTheOperationOnce() = againstALink().check(QueuedCancelTableModel::class.java)

    @Test
    fun aCancelInAPassGivesNothingBackUnderTheLanesHands() = againstAPassThenALink().check(QueuedCancelTableModel::class.java)

    @Test
    fun aCancelAndTheStoresAnswerMeet() = againstTheStoresAnswer().check(QueuedCancelTableModel::class.java)

    @Test
    fun aCancelAndTheEndDecideTheOperationOnce() = againstTheEnd().check(QueuedCancelTableModel::class.java)

    @Test
    fun aCancelThatLooksAndThenStoresIsCaught() {
        assertFailsWith<LincheckAssertionError> { againstALink().check(CheckThenCancelModel::class.java) }
    }
}
