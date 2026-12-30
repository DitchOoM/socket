package com.ditchoom.trace

import com.ditchoom.outcome.Value
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What a callback the event loop's thread runs may allocate, and how often that is measured. A callback that allocates over
 * [budgetBytes] in one call is counted and kept as a [CallbackAllocated] while flight evidence is kept. Measured where the
 * platform has a per-thread allocation counter (the JVM), once in every [sampleEvery] callbacks: the counter costs a call, and the
 * sampled calls stand for the rest. Process-wide, like [FlightEvidence]; a test sets it for its body (`failOnLoopAllocation` in the published testkit).
 */
@InternalTraceApi
@OptIn(ExperimentalAtomicApi::class)
object LoopCallbackWatch {
    /** A callback is allowed this much before it is reported, unless a test says otherwise. */
    const val DEFAULT_BUDGET_BYTES: Long = 1024L

    /** One call in this many is measured, unless a test says otherwise. */
    const val DEFAULT_SAMPLE_EVERY: Int = 16

    private val budget = AtomicLong(DEFAULT_BUDGET_BYTES)
    private val every = AtomicInt(DEFAULT_SAMPLE_EVERY)

    fun budgetBytes(): Long = budget.load()

    fun sampleEvery(): Int = every.load()

    /** Sets the budget and the sampling; answers what it was, to put back with [restore]. */
    fun set(
        budgetBytes: Long,
        sampleEvery: Int,
    ): Settings {
        val before = Settings(budget.load(), every.load())
        budget.store(budgetBytes)
        every.store(sampleEvery.coerceAtLeast(1))
        return before
    }

    fun restore(settings: Settings) {
        budget.store(settings.budgetBytes)
        every.store(settings.sampleEvery)
    }

    /** The budget and sampling that were set. */
    @Value
    class Settings(
        val budgetBytes: Long,
        val sampleEvery: Int,
    )
}
