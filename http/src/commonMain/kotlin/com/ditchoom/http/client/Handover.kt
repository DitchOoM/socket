package com.ditchoom.http.client

import kotlin.concurrent.atomics.AtomicInt

/**
 * Who releases an attempt's content (the response pieces it holds) when the caller may leave as the lane answers: one
 * word, settled by one compare-and-set, so exactly one side releases. The lane owns the content until it hands it over
 * ([laneReleases], before it resumes the caller); a caller that leaves first ([callerReleases]) leaves it to the lane,
 * which releases it and every piece after ([isLeft]).
 */
internal class Handover {
    private val turn = AtomicInt(LANE)

    /** Caller, before the lane can see the attempt: the lane owns its content. */
    fun reset() = turn.store(LANE)

    /** Lane, handing the content over: true when the caller already left, so the lane releases it (told once). */
    fun laneReleases(): Boolean = !turn.compareAndSet(LANE, CALLER) && turn.compareAndSet(LEFT, FREED)

    /** Caller, leaving: true when the content was handed over, so the caller releases it (told once). */
    fun callerReleases(): Boolean = !turn.compareAndSet(LANE, LEFT) && turn.compareAndSet(CALLER, TAKEN)

    /** Lane: the caller left before the hand-over, so whatever the lane holds or stores is the lane's to release. */
    val isLeft: Boolean get() = turn.load() >= LEFT

    private companion object {
        const val LANE = 0
        const val CALLER = 1
        const val TAKEN = 2
        const val LEFT = 3
        const val FREED = 4
    }
}
