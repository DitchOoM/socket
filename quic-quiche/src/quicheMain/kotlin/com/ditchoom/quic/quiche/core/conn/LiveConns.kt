package com.ditchoom.quic.quiche.core.conn

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * The connections this process made and has not yet released: counted when one is made and when the release that frees quiche's
 * connection and then its memory (the runs it took from its factory) has run. The release runs on the connection's loop after the
 * connection ended and its close returned, so what the memory is back in the pool is told here, by [awaitAtMost], and not waited
 * out. A count moves once per connection, never per packet.
 */
internal object LiveConns {
    private val live = MutableStateFlow(0)

    /** Connections made and not yet released. */
    val count: Int get() = live.value

    fun made() {
        live.update { it + 1 }
    }

    fun released() {
        live.update { it - 1 }
    }

    /** Suspends until at most [count] connections are unreleased. A connection nobody ends holds this up. */
    suspend fun awaitAtMost(count: Int) {
        live.first { it <= count }
    }
}
