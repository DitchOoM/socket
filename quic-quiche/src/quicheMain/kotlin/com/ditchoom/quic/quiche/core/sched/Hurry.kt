package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.transport.AttemptHint
import com.ditchoom.transport.InternalSocketApi

/**
 * Who a socket tells that the network answered its datagrams with port unreachable: the address race a client connect runs in,
 * or nobody. It is a hint and nothing more, since ICMP can be forged: the race may start its next address now, and the
 * connection goes on with its handshake and its own time limit either way.
 */
@OptIn(InternalSocketApi::class)
internal sealed interface Hurry {
    /** A connect outside a race, a server, a lent channel. */
    data object Nobody : Hurry

    /** The address race of [hint]. */
    class Next(
        val hint: AttemptHint,
    ) : Hurry
}

@OptIn(InternalSocketApi::class)
internal fun Hurry.portUnreachable() =
    when (this) {
        is Hurry.Nobody -> Unit
        is Hurry.Next -> hint.portUnreachable()
    }
