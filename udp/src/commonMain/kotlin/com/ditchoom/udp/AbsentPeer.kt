@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.udp

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The word a read of a connected channel heard that its peer cannot be reached (an ICMP answer to an earlier send), kept for the next send,
 * which tells it once. A datagram that lands after it says that the peer is there, and takes the word back. Any thread.
 */
internal class AbsentPeer {
    /** What the next send has to tell. */
    enum class Word { None, CannotBeReached }

    private val word = AtomicReference(Word.None)

    /** A read heard it. */
    fun heard() = word.store(Word.CannotBeReached)

    /** A datagram came. Reads only, on the usual way: nothing is written for a datagram when there is no word. */
    fun landed() {
        if (word.load() != Word.None) word.store(Word.None)
    }

    /** What this send tells, taken so that no other tells it. */
    fun take(): Word = if (word.load() == Word.None) Word.None else word.exchange(Word.None)
}
