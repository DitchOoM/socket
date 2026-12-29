package com.ditchoom.outcome

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * An owner's budget while failures of it are made and handled and the owner ends. In every order the process has back, once the owner ended,
 * exactly what it had before: no byte twice, which would raise the ceiling for everybody, and none kept.
 *
 * [ClosedBesideModel] is the control: a budget whose end stands in a word beside the one that counts. It must fail.
 */
abstract class EvidenceBudgetModel {
    private var before = 0L

    /** What the process has left for everybody. */
    protected abstract fun process(): Long

    /** A failure keeps [PIECE] bytes. */
    protected abstract fun make()

    /** The failure of [prepare] is handled: once, whoever calls. */
    protected abstract fun handle()

    protected abstract fun prepare()

    protected abstract fun end()

    @Operation(runOnce = true)
    fun oneFailureIsThere() {
        before = process()
        prepare()
    }

    @Operation(runOnce = true)
    fun anotherIsMade() = make()

    @Operation(runOnce = true)
    fun theFirstIsHandled() = handle()

    @Operation(runOnce = true)
    fun theOwnerEnds() = end()

    @Validate
    fun theProcessHasExactlyWhatItHad() {
        end()
        handle()
        check(process() == before) { "the process has ${process() - before} bytes more than before" }
    }

    protected companion object {
        const val PIECE = 8
    }
}

class RealEvidenceBudgetModel : EvidenceBudgetModel() {
    // Somebody else holds a part of the ceiling: what is given back twice would be cut off at the top otherwise.
    private val others = EvidenceBudget(limits(64)).also { it.reserve(64) }.let { }
    private val budget = EvidenceBudget(limits(4L * PIECE))
    private var first = Evidence.None

    override fun process(): Long {
        val all = EvidenceBudget(limits(Long.MAX_VALUE))
        return all.reserve(Long.MAX_VALUE).toLong().also { all.close() }
    }

    override fun prepare() {
        first = budget.capture(PIECE.toLong(), PIECE) { 0 }
    }

    override fun make() = budget.capture(PIECE.toLong(), PIECE) { 0 }.let { }

    override fun handle() = first.release()

    override fun end() = budget.close()

    private fun limits(total: Long) = EvidenceLimits.Default.withPerFailureBytes(Int.MAX_VALUE).withTotalBytes(total)
}

class ClosedBesideModel : EvidenceBudgetModel() {
    private val process = AtomicLong(1_000)
    private val left = AtomicLong(TOTAL)
    private val closed = AtomicBoolean()
    private val handled = AtomicBoolean()

    override fun process(): Long = process.get()

    override fun prepare() = make()

    override fun make() {
        if (closed.get()) return
        left.addAndGet(-PIECE.toLong())
        process.addAndGet(-PIECE.toLong())
    }

    override fun handle() {
        if (!handled.compareAndSet(false, true) || closed.get()) return
        left.addAndGet(PIECE.toLong())
        process.addAndGet(PIECE.toLong())
    }

    override fun end() {
        if (closed.compareAndSet(false, true)) process.addAndGet(TOTAL - left.getAndSet(TOTAL))
    }

    private companion object {
        const val TOTAL = 32L
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(4_000)
        .addCustomScenario {
            initial { actor(EvidenceBudgetModel::oneFailureIsThere) }
            parallel {
                thread { actor(EvidenceBudgetModel::anotherIsMade) }
                thread { actor(EvidenceBudgetModel::theFirstIsHandled) }
                thread { actor(EvidenceBudgetModel::theOwnerEnds) }
            }
        }

class EvidenceBudgetLincheckTest {
    @Test
    fun aClosedBudgetGivesTheProcessBackWhatItTookAndNoMore() = options().check(RealEvidenceBudgetModel::class.java)
}

class ClosedBesideLincheckTest {
    @Test
    fun anEndBesideTheCountIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(ClosedBesideModel::class.java) }
        assertContains(found.stackTraceToString(), "bytes more than before")
    }
}
