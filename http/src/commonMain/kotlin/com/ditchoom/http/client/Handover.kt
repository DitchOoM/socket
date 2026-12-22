package com.ditchoom.http.client

import kotlin.concurrent.atomics.AtomicLong
import kotlin.jvm.JvmInline

/** One attempt's use of a [Reception]. Numbers only go up, so an event that carries one names no other attempt. */
@JvmInline
internal value class Turn(
    val number: Long,
)

/** What the lane's event for a turn found. */
internal sealed interface Admission {
    /** The attempt is under way. */
    object Open : Admission

    /** Its caller left: whatever the lane holds is the lane's to release. */
    object Left : Admission

    /** It is over: an event of it must touch nothing. */
    object Late : Admission
}

/**
 * Whose an attempt's content is (the response pieces it holds), when its caller may leave as the lane answers, and
 * which attempt that is: one word, the [Turn] and its state, moved only by compare-and-set. So exactly one side
 * releases the content, and a late event (its turn over, or another's by now) is told so whatever happened since.
 *
 * The lane has the turn from [begin] until it hands the content over ([finish], before it resumes the caller); it never
 * acts on a turn after that. A caller that leaves first ([leave]) leaves the turn to the lane for good. The next turn
 * begins only on one the lane finished and nobody left ([isDone]): while the lane's turn is open nothing can begin
 * another, so what it checks with [admit] still holds when it acts.
 */
internal class Handover {
    private val word = AtomicLong(DONE)

    /** Caller, before the lane can see the attempt: the next turn, the lane's. Only when [isDone]. */
    fun begin(): Turn {
        val turn = Turn((word.load() ushr BITS) + 1)
        word.store(of(turn, LANE))
        return turn
    }

    /** Caller: the lane finished the last turn and its caller stayed for it, so no event and no cancel of it is to come. */
    val isDone: Boolean get() = word.load() and STATE == DONE

    /** Whether [turn] handed its caller pieces, or may have: it streamed. */
    fun hasStreamed(turn: Turn): Boolean = word.load().let { it ushr BITS == turn.number && it and STREAMED != 0L }

    /** Caller: whether it left [turn]. */
    fun isLeft(turn: Turn): Boolean = word.load().let { it ushr BITS == turn.number && it and STATE >= TAKEN }

    /** Lane: what an event of [turn] may do. */
    fun admit(turn: Turn): Admission = admit(turn, word.load())

    /** Lane: [turn]'s pieces go to the caller's handler from here. False when the caller left first. */
    fun stream(turn: Turn): Boolean = word.compareAndSet(of(turn, LANE), of(turn, LANE or STREAMED))

    /** Lane, done with [turn]: its content is the caller's from here, or the lane's to release, or it was over already. Once. */
    fun finish(turn: Turn): Admission {
        while (true) {
            val w = word.load()
            val found = admit(turn, w)
            val next = if (found == Admission.Open) DONE else FREED
            if (found == Admission.Late || word.compareAndSet(w, w and STATE.inv() or next)) return found
        }
    }

    /** Caller, leaving [turn]: true when its content was handed over, so the caller releases it. Told once. */
    fun leave(turn: Turn): Boolean {
        while (true) {
            val w = word.load()
            if (w ushr BITS != turn.number) return false
            val next =
                when (w and STATE) {
                    LANE -> LEFT
                    DONE -> TAKEN
                    else -> return false
                }
            if (word.compareAndSet(w, w and STATE.inv() or next)) return next == TAKEN
        }
    }

    private fun admit(
        turn: Turn,
        w: Long,
    ): Admission =
        when {
            w ushr BITS != turn.number -> Admission.Late
            w and STATE == LANE -> Admission.Open
            w and STATE == LEFT -> Admission.Left
            else -> Admission.Late
        }

    private companion object {
        const val BITS = 4
        const val STATE = 7L
        const val STREAMED = 8L

        const val LANE = 0L
        const val DONE = 1L
        const val TAKEN = 2L
        const val LEFT = 3L
        const val FREED = 4L

        fun of(
            turn: Turn,
            state: Long,
        ): Long = turn.number shl BITS or state
    }
}
