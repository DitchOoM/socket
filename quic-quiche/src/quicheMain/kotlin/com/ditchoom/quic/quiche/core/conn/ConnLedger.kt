package com.ditchoom.quic.quiche.core.conn

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The connections one endpoint made and has not yet released: counted when one is made and when the release that frees quiche's
 * connection and then its memory (the runs it took from its factory) has run. The release runs on the connection's loop after the
 * connection ended and its close returned, so that the memory is back in the pool is told here, by [unreleased] (a caller
 * awaits `first { it == 0 }`), and not waited out. The endpoint's own. A count moves once per connection, never per packet.
 */
internal class ConnLedger {
    private val live = MutableStateFlow(0)

    /** Connections made and not yet released, as a state a caller can await. */
    val unreleased: StateFlow<Int> = live.asStateFlow()

    fun made() {
        live.update { it + 1 }
    }

    fun released() {
        live.update { it - 1 }
    }
}
