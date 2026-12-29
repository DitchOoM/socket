package com.ditchoom.quic.quiche

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/** The options of a model whose scenarios are written out: each of its orders, up to a budget that takes seconds. */
internal fun shortModel(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(LincheckBudget.scaled(3_000))

/** Runs [check], the control of a model, which must fail with [words]: a failure of the checker itself is the same exception. */
internal fun caughtSaying(
    words: String,
    check: () -> Unit,
) {
    val found = assertFailsWith<LincheckAssertionError> { check() }
    assertContains(found.stackTraceToString(), words)
}
