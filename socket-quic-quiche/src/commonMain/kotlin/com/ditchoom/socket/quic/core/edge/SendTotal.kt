@file:OptIn(ExperimentalAtomicApi::class, InternalQuicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.InternalQuicApi
import com.ditchoom.socket.quic.core.observe.Published
import com.ditchoom.socket.quic.quicSendMemoryBytes
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What every connection of the process has queued for sending and quiche has not taken, as the connections [claim] it
 * in coarse grants: a connection's loop claims and releases in steps of [SEND_STEP] as its own queue moves, so a send
 * touches nothing here. It gates nothing itself: a connection reads [percentFull] and tightens its own streams'
 * bounds as it rises (see [SendBudget]).
 *
 * The capacity is the process's setting ([com.ditchoom.socket.quic.QuicSendMemory]), read each time, so a change
 * applies at the next look of every connection. Any thread.
 */
@Published
internal class SendTotal(
    private val capacity: () -> Long = ::quicSendMemoryBytes,
) {
    private val claimed = AtomicLong(0L)

    fun capacity(): Long = capacity.invoke()

    /** The bytes claimed now. */
    fun claimed(): Long = claimed.load()

    fun claim(bytes: Long) {
        claimed.addAndFetch(bytes)
    }

    fun release(bytes: Long) {
        claimed.addAndFetch(-bytes)
    }

    /** How full the total is, in percent of its capacity, past 100 when connections hold more than it. */
    fun percentFull(): Int = (claimed.load() * 100 / maxOf(1L, capacity())).coerceAtMost(PERCENT_CEILING).toInt()

    companion object {
        /** Every connection of the process. */
        val Process = SendTotal()

        private const val PERCENT_CEILING = 10_000L
    }
}

/** The step a connection claims its queue from the process total in: a claim moves when the queue moved by this much. */
internal const val SEND_STEP = 16 * 1024
