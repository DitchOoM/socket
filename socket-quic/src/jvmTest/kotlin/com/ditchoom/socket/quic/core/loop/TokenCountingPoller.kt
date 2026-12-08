package com.ditchoom.socket.quic.core.loop

import com.ditchoom.socket.loop.Nanos
import com.ditchoom.socket.loop.NextDue
import com.ditchoom.socket.loop.Poller
import com.ditchoom.socket.loop.ReadyTokens
import com.ditchoom.socket.loop.SocketRef
import com.ditchoom.socket.loop.WakeCause
import com.ditchoom.socket.loop.WriteInterest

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
