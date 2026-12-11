package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.transport.loop.Nanos
import com.ditchoom.transport.loop.NextDue
import com.ditchoom.transport.loop.Poller
import com.ditchoom.transport.loop.ReadyTokens
import com.ditchoom.transport.loop.SocketRef
import com.ditchoom.transport.loop.WakeCause
import com.ditchoom.transport.loop.WriteInterest

/** A poller that counts what was added and removed, by token. */
internal class TokenCountingPoller : Poller {
    val added = ArrayList<Int>()
    val removed = ArrayList<Int>()

    override fun add(
        socket: SocketRef,
        token: Int,
    ) {
        added += token
    }

    override fun remove(token: Int) {
        removed += token
    }

    override fun interest(
        token: Int,
        write: WriteInterest,
    ) = Unit

    override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause = WakeCause.Woken

    override fun wake() = Unit

    override fun close() = Unit
}
