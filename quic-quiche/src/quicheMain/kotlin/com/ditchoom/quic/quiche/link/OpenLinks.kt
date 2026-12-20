package com.ditchoom.quic.quiche.link

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * The sockets this process holds open through [LinkBatchIo], counted as each opens and as each is closed: the one place that
 * says a closed socket's descriptor is gone, so a caller that needs it gone awaits [awaitAtMost] and does not wait out a clock.
 * A socket whose connection ended is closed on its loop's next pass, after the connection's own close returned; this is how that
 * close is told. A count moves once per socket, never per packet.
 */
internal object OpenLinks {
    private val open = MutableStateFlow(0)

    /** Sockets open now. */
    val count: Int get() = open.value

    fun opened() {
        open.update { it + 1 }
    }

    fun closed() {
        open.update { it - 1 }
    }

    /** Suspends until at most [count] sockets are open: every close that began has ended. A socket nobody closes holds this up. */
    suspend fun awaitAtMost(count: Int) {
        open.first { it <= count }
    }
}
