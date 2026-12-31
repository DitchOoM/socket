package com.ditchoom.websocket

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome

/** A test expected a message and the stream had ended with [end]. */
internal class UnexpectedEnd(
    val end: Failure,
) : AssertionError() {
    override fun toString(): String = "UnexpectedEnd($end)"
}

/** A test expected the stream to end and it delivered a message. */
internal class UnexpectedMessage : AssertionError()

/** The received value; the end the stream came to is a failed test. */
internal fun <T> Outcome<T, Failure>.message(): T = fold({ it }, { throw UnexpectedEnd(it) })

/** The end the stream came to; a message is a failed test. */
internal fun <T> Outcome<T, Failure>.ended(): Failure = fold({ throw UnexpectedMessage() }, { it })
