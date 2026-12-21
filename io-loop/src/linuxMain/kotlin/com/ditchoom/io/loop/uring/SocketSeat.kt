package com.ditchoom.io.loop.uring

import kotlin.concurrent.AtomicReference

/**
 * One socket's place in the ring's open-socket count. [IoUringManager.onSocketOpened] counts the socket and answers its seat;
 * the socket closes through the seat. A socket that is not open yet holds [Unopened], whose close counts nothing.
 */
sealed interface SocketSeat {
    /** The socket closed: uncounts it. */
    fun close()

    /** No socket is counted: closing it counts nothing. */
    data object Unopened : SocketSeat {
        override fun close() = Unit
    }

    /** A socket counted open. */
    class Counted internal constructor() : SocketSeat {
        override fun close() {
            IoUringManager.onSocketClosed()
        }
    }
}
