package com.ditchoom.transport

import com.ditchoom.outcome.FailureException
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * Runs [block], expects it to throw an exception that carries a failure (a [TransportException], or a test's own, like
 * [LocalCloseEndedRead]), and answers that failure as the leaf [F]: what `assertFailsWith<SomeLeafException>` was when each leaf
 * was its own exception class.
 */
inline fun <reified F : TransportFailure> assertFailsWithFailure(
    message: String,
    block: () -> Unit,
): F = assertIs<F>(assertIs<FailureException>(assertFailsWith<Throwable>(message, block)).failure)

/** [assertFailsWithFailure] with no message. */
inline fun <reified F : TransportFailure> assertFailsWithFailure(block: () -> Unit): F =
    assertIs<F>(assertIs<FailureException>(assertFailsWith<Throwable>(block = block)).failure)
