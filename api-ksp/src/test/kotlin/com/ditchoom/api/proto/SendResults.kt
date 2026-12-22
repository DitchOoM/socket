package com.ditchoom.api.proto

/** How a lane stopped carrying. */
sealed interface End {
    /** The peer finished sending. */
    data object PeerFinished : End

    /** The peer answered and closed its side. */
    data object Answered : End

    /** The lane was cancelled. */
    data object Cancelled : End
}

/** What a lane took from a send that waited for room. */
sealed interface SendResult

/** What a lane took from a send that did not wait for room. */
sealed interface TrySendResult

/** The lane took the message. */
data object Taken : SendResult, TrySendResult

/** The lane ended with [end] instead of taking the message. */
data class Ended(
    val end: End,
) : SendResult,
    TrySendResult

/** The lane is full and has [roomBytes] of room left. */
data class Full(
    val roomBytes: Long,
) : TrySendResult
