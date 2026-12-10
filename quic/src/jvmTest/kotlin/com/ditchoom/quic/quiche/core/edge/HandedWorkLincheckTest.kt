@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** Work that does nothing inside: the hand-off of a [HandedWork] is what is checked. */
private class IdleHanded : HandedWork<ReadAnswer>() {
    override fun run(inside: Inside) = Unit

    override fun gone(end: ConnEnd) = Unit

    init {
        answerTaken()
    }

    /** The caller that claimed the work starts its operation. */
    fun open(): Turn = arm()
}

/** What the caller made of the answer it took: the number it was tagged with, none landed, or a cancellation. */
private const val NOTHING = -1
private const val CANCELLED = -2

private fun tagOf(answer: HandPhase<ReadAnswer>): Int =
    when (answer) {
        is ReadAnswer.Reset -> answer.code.value.toInt()
        is ReadAnswer.Cancelled -> CANCELLED
        else -> NOTHING
    }

/**
 * The hand-off of work that runs again and again, model checked against the plain account of it: a caller arms it, the
 * connection answers it once or takes it back, the caller consumes the answer, and only then can it arm it again.
 * **A cancellation that names an earlier operation never reaches the next one**, and an answer is consumed exactly as it
 * landed. The caller is one thread; the connection (answers and takebacks) is one thread, as inside it is.
 * The `*BrokenLincheckTest` classes are the same hand-off with one defect each and MUST fail.
 */
class HandedWorkLincheckTest {
    private val work = IdleHanded()

    @Operation(nonParallelGroup = "caller")
    fun arm(): Int = if (work.claim() == Owned.Got) work.open().number else NOTHING

    @Operation(nonParallelGroup = "caller")
    fun consume(): Int {
        val tag = tagOf(work.hand.current())
        if (tag != NOTHING) work.answerTaken()
        return tag
    }

    /** The connection answers the operation it runs: whichever is on the hand. */
    @Operation(nonParallelGroup = "inside")
    fun answer(
        @Param(gen = IntGen::class, conf = "0:5") tag: Int,
    ): Boolean = work.hand.answer(ReadAnswer.Reset(QuicAppErrorCode(tag.toLong()))) == com.ditchoom.quic.quiche.core.observe.Landed.First

    /** The takeback of the operation [of], which may be long answered. */
    @Operation(nonParallelGroup = "inside")
    fun withdraw(
        @Param(gen = IntGen::class, conf = "1:3") of: Int,
    ): Boolean {
        if (!work.inFlight(Turn(of))) return false
        return work.hand.answer(ReadAnswer.Cancelled) == com.ditchoom.quic.quiche.core.observe.Landed.First
    }

    @Test
    fun aLateTakebackNeverReachesTheNextOperationAndAnAnswerIsConsumedAsItLanded() = check(this::class.java)
}

private fun check(test: Class<*>) {
    ModelCheckingOptions()
        .sequentialSpecification(HandedWorkSpec::class.java)
        .threads(2)
        .actorsPerThread(5)
        .actorsBefore(0)
        .actorsAfter(0)
        .iterations(LincheckBudget.scaled(60))
        .invocationsPerIteration(LincheckBudget.scaled(2_000))
        .check(test)
}

/** The account the hand-off must keep: idle, then on the hand, then answered, then consumed and idle again. */
class HandedWorkSpec {
    private var turn = 0
    private var phase = 0
    private var tag = NOTHING

    fun arm(): Int {
        if (phase != 0) return NOTHING
        turn += 1
        phase = 1
        return turn
    }

    fun consume(): Int {
        if (phase != 2) return NOTHING
        phase = 0
        return tag
    }

    fun answer(tag: Int): Boolean {
        if (phase != 1) return false
        this.tag = tag
        phase = 2
        return true
    }

    fun withdraw(of: Int): Boolean {
        if (phase != 1 || of != turn) return false
        tag = CANCELLED
        phase = 2
        return true
    }
}

/** The hand-off with the takeback landing on whatever is on the hand, as when it names no operation. MUST fail. */
class UnnamedTakebackBrokenLincheckTest {
    private val work = IdleHanded()

    @Operation(nonParallelGroup = "caller")
    fun arm(): Int = if (work.claim() == Owned.Got) work.open().number else NOTHING

    @Operation(nonParallelGroup = "caller")
    fun consume(): Int {
        val tag = tagOf(work.hand.current())
        if (tag != NOTHING) work.answerTaken()
        return tag
    }

    @Operation(nonParallelGroup = "inside")
    fun answer(
        @Param(gen = IntGen::class, conf = "0:5") tag: Int,
    ): Boolean = work.hand.answer(ReadAnswer.Reset(QuicAppErrorCode(tag.toLong()))) == com.ditchoom.quic.quiche.core.observe.Landed.First

    @Operation(nonParallelGroup = "inside")
    fun withdraw(
        @Param(gen = IntGen::class, conf = "1:3") of: Int,
    ): Boolean = work.hand.answer(ReadAnswer.Cancelled) == com.ditchoom.quic.quiche.core.observe.Landed.First

    @Test
    fun aTakebackThatNamesNoOperationCancelsTheNextOne() {
        assertFailsWith<LincheckAssertionError> { check(this::class.java) }
    }
}

/** The caller takes the hand back before it reads the answer: the answer it read was never the one that landed. MUST fail. */
class ResetBeforeConsumedBrokenLincheckTest {
    private val work = IdleHanded()

    @Operation(nonParallelGroup = "caller")
    fun arm(): Int = if (work.claim() == Owned.Got) work.open().number else NOTHING

    @Operation(nonParallelGroup = "caller")
    fun consume(): Int {
        val landed = work.hand.current()
        work.answerTaken()
        return if (landed is HandAnswer) tagOf(landed) else NOTHING
    }

    @Operation(nonParallelGroup = "inside")
    fun answer(
        @Param(gen = IntGen::class, conf = "0:5") tag: Int,
    ): Boolean = work.hand.answer(ReadAnswer.Reset(QuicAppErrorCode(tag.toLong()))) == com.ditchoom.quic.quiche.core.observe.Landed.First

    @Operation(nonParallelGroup = "inside")
    fun withdraw(
        @Param(gen = IntGen::class, conf = "1:3") of: Int,
    ): Boolean {
        if (!work.inFlight(Turn(of))) return false
        return work.hand.answer(ReadAnswer.Cancelled) == com.ditchoom.quic.quiche.core.observe.Landed.First
    }

    @Test
    fun anAnswerTheCallerResetBeforeItConsumedItIsLost() {
        assertFailsWith<LincheckAssertionError> { check(this::class.java) }
    }
}

/**
 * The turn moves after the hand opens instead of before: for a moment the next operation is on the hand under the
 * earlier turn, so a late takeback of the earlier operation lands on it. MUST fail.
 */
class TurnAfterOpenBrokenLincheckTest {
    private val hand = Hand.claimed<ReadAnswer>().also { it.taken() }
    private val number = AtomicInt(0)

    @Operation(nonParallelGroup = "caller")
    fun arm(): Int {
        if (hand.current() !== AnswerTaken) return NOTHING
        hand.open()
        return number.addAndFetch(1)
    }

    @Operation(nonParallelGroup = "caller")
    fun consume(): Int {
        val tag = tagOf(hand.current())
        if (tag != NOTHING) hand.taken()
        return tag
    }

    @Operation(nonParallelGroup = "inside")
    fun answer(
        @Param(gen = IntGen::class, conf = "0:5") tag: Int,
    ): Boolean = hand.answer(ReadAnswer.Reset(QuicAppErrorCode(tag.toLong()))) == com.ditchoom.quic.quiche.core.observe.Landed.First

    @Operation(nonParallelGroup = "inside")
    fun withdraw(
        @Param(gen = IntGen::class, conf = "1:3") of: Int,
    ): Boolean {
        if (!hand.isOpen() || number.load() != of) return false
        return hand.answer(ReadAnswer.Cancelled) == com.ditchoom.quic.quiche.core.observe.Landed.First
    }

    @Test
    fun aTakebackRacingTheNextArmingLandsOnIt() {
        assertFailsWith<LincheckAssertionError> { check(this::class.java) }
    }
}
