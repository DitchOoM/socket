package com.ditchoom.io.pipe

import com.ditchoom.io.InternalIoApi

/**
 * Whose turn it is in a direction that is read: the peer's while a read waits for it, the reader's at any other time. Whoever measures how
 * long a peer has been silent counts only the first. Every call is the reader's own, one after the other; [waits] may come again within one wait.
 */
@InternalIoApi
interface ReadTurns {
    /** A read found nothing and is about to wait for the peer. */
    fun waits()

    /** The reader takes a piece: it is at work, whether or not it waited. Said while the piece is still there to be seen. */
    fun took()

    /** The wait is over with nothing: its deadline passed, or its caller was cancelled. */
    fun gaveUp()

    /** Nobody measures. */
    object Untold : ReadTurns {
        override fun waits() = Unit

        override fun took() = Unit

        override fun gaveUp() = Unit
    }
}
