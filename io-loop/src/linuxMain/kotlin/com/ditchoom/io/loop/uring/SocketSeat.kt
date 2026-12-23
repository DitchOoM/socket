package com.ditchoom.io.loop.uring

import kotlin.concurrent.AtomicReference

/**
 * One socket's place in the ring's open-socket count. [IoUringManager.onSocketOpened] counts the socket and answers its seat;
 * the socket closes through the seat. A socket that is not open yet holds [Unopened], whose close counts nothing. However many
 * times a close is asked of a seat, the socket is uncounted once: a double close cannot lower the count under sockets that
 * are still open.
 */
sealed interface SocketSeat {
    /** The socket closed: uncounts it, the first time only. */
    fun close()

    /** No socket is counted: closing it counts nothing. */
    data object Unopened : SocketSeat {
        override fun close() = Unit
    }

    /** A socket counted open, until its first close. */
    class Counted internal constructor(
        private val engine: IoUringEngine,
    ) : SocketSeat {
        /** Whether the socket is still counted: left once, by the one close that wins the swap. */
        private sealed interface Place {
            data object Counted : Place

            data object Left : Place
        }

        private val place = AtomicReference<Place>(Place.Counted)

        override fun close() {
            if (place.compareAndSet(Place.Counted, Place.Left)) engine.onSocketClosed()
        }
    }
}
