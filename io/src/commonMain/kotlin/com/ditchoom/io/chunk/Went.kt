package com.ditchoom.io.chunk

import com.ditchoom.io.InternalIoApi

/** Knows what went of a write, now or once it is asked. */
@InternalIoApi
sealed interface KnowsWhatWent {
    fun went(): Went
}

/** What had left of a write when its caller's bound passed. Asked of the write itself, so two writes that end at once never answer for each other. */
@InternalIoApi
sealed interface Went : KnowsWhatWent {
    override fun went(): Went = this

    /** No byte of it left, and none will: the link goes on, and the write may be made again. */
    data object Nothing : Went

    /**
     * [bytes] of it left, never 0: nothing can follow a part, so the link ends. Where the system had the bytes and never said how many of them it
     * sent, all it had count.
     */
    class Part(
        val bytes: Long,
    ) : Went {
        override fun toString(): String = "Part($bytes)"
    }

    /** All of it, in the moment the bound passed: the write is done, and the link goes on. */
    data object Whole : Went
}

/** Who asks what went of a write, should its bound pass. */
@InternalIoApi
sealed interface AsksWhatWent {
    /** The write, its last buffer for a message of several, as it is submitted. */
    fun about(last: PendingWrite)

    /** A caller that waits without a bound of its own. */
    data object NoOne : AsksWhatWent {
        override fun about(last: PendingWrite) = Unit
    }
}

/** One bounded write's caller. */
@InternalIoApi
class WhatWent : AsksWhatWent {
    /** The write once it is submitted, and its answer where the link uses it again: a write that was never submitted sent nothing. */
    private var knows: KnowsWhatWent = Went.Nothing

    override fun about(last: PendingWrite) {
        knows = last
    }

    /** For a write its link uses again: the answer, read before the next caller has it. */
    internal fun isKnown(went: Went) {
        knows = went
    }

    /** Once the wait is over. */
    fun went(): Went = knows.went()
}
