package com.ditchoom.transport

import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * Runs [block], expects a [TransportException], and answers its failure as the leaf [F]: what `assertFailsWith<SomeLeafException>`
 * was when each leaf was its own exception class.
 */
inline fun <reified F : TransportFailure> assertFailsWithFailure(
    message: String,
    block: () -> Unit,
): F = assertIs<F>(assertFailsWith<TransportException>(message, block).failure)

/** [assertFailsWithFailure] with no message. */
inline fun <reified F : TransportFailure> assertFailsWithFailure(block: () -> Unit): F = assertIs<F>(assertFailsWith<TransportException>(block = block).failure)
