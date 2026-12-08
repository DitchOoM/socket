@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.sched

import com.ditchoom.socket.quic.core.observe.Published
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/** How a flush ended. */
internal enum class Flushed {
    Sent,

    /** The socket is full, or lanes hold datagrams that go first: wait until it is writable. */
    Full,

    /** The socket died; the rest was dropped. */
    Dead,
}

/** Whether a socket's handed-over lanes still hold datagrams it has not taken. */
internal enum class LanesAhead {
    /** None: a send may go to the socket now. */
    None,

    /** Some: a send goes behind them, so a connection's datagrams leave in the order it wrote them. */
    Waiting,
}

/**
 * The count of a socket's lanes handed to the loop and not yet finished. A lane is counted by its caller before the
 * caller leaves its connection and the loop is told, and uncounted by the loop once the last of it was sent or dropped:
 * whoever enters that connection next, the loop or a caller, sees it [LanesAhead.Waiting] and sends nothing of the
 * connection ahead of it.
 */
@Published
internal class LanesOwed {
    private val owed = AtomicInt(0)

    /** Any thread, the caller handing its lane over, before it leaves its connection. */
    fun handedOver() {
        owed.incrementAndFetch()
    }

    /** Loop thread: a handed-over lane's datagrams were all sent or dropped. */
    fun finished() {
        owed.decrementAndFetch()
    }

    fun ahead(): LanesAhead = if (owed.load() == 0) LanesAhead.None else LanesAhead.Waiting
}
