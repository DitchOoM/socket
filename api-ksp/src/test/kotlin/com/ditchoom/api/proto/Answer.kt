package com.ditchoom.api.proto

/** The answer of one call: a value, a refusal, or a call that never reached an answer. */
sealed interface Answer<out T, out E> {
    /** The peer answered with [value]. */
    data class Ok<out T>(
        val value: T,
    ) : Answer<T, Nothing>

    /** The peer refused with [error]. */
    data class Refused<out E>(
        val error: E,
    ) : Answer<Nothing, E>

    /** The call itself failed before the peer answered. */
    data class Failed(
        val failure: CallFailure,
    ) : Answer<Nothing, Nothing>
}

/** Why a call failed before the peer answered. */
sealed interface CallFailure {
    /** The peer answered with a status the API does not name. */
    data class UnexpectedStatus(
        val code: Int,
    ) : CallFailure

    /** There is no connection to answer on. */
    data object NotConnected : CallFailure
}
