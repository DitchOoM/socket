@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.io.ReadInProgress
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline

/** The turn to read was given back by one that did not have it: whoever gives it back took it before, so this is its own bug. */
internal class NobodysReadGivenBack : IllegalStateException()

/**
 * Who reads a seat's plain bytes: a caller, for one read, or a receiver ([com.ditchoom.tcp.receiveFrames]), for good. One word a connection,
 * and nobody ever waits for it.
 *
 * Callers do not meet here: the link's scoped reads have one read at a time and refuse a second one with [ReadInProgress] before it asks the
 * seat. So whoever finds the word taken is a receiver beside a read, which is answered at once that somebody reads, or a read beside a
 * receiver, which is refused: a receiver does not leave, so there is nothing to wait for.
 *
 * TLS needs no word: its records are read in a turn of their own, and a connection under TLS takes no receiver on its seat.
 */
@JvmInline
internal value class WhoReads private constructor(
    private val word: AtomicReference<Reader>,
) {
    constructor() : this(AtomicReference(Reader.Nobody))

    enum class Reader { Nobody, Caller, Receiver }

    /** Runs [read] as the caller's read; [taken] instead while another reads. */
    inline fun <T> readOr(
        taken: () -> T,
        read: () -> T,
    ): T {
        if (!word.compareAndSet(Reader.Nobody, Reader.Caller)) return taken()
        try {
            return read()
        } finally {
            givenBackBy(Reader.Caller)
        }
    }

    /** Runs [read] as the caller's read, however it ends: a value, a throw or a cancel. Throws [ReadInProgress] while another reads. */
    inline fun <T> reading(read: () -> T): T = readOr(taken = { throw ReadInProgress() }, read)

    /**
     * A receiver takes the reads and [push] gives it the connection. It has them for good once that answers [PushInstall.Installed]; else they
     * are given back, and callers learn from the connection itself how it ended. [PushInstall.Busy] while another reads.
     */
    inline fun receiverTakes(push: () -> PushInstall): PushInstall {
        if (!word.compareAndSet(Reader.Nobody, Reader.Receiver)) return PushInstall.Busy
        var installed: PushInstall = PushInstall.Busy
        try {
            installed = push()
        } finally {
            if (installed !== PushInstall.Installed) givenBackBy(Reader.Receiver)
        }
        return installed
    }

    fun givenBackBy(reader: Reader) {
        if (!word.compareAndSet(reader, Reader.Nobody)) throw NobodysReadGivenBack()
    }
}
