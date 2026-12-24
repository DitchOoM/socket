package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest

/** A poller that counts what was added and removed, by token. */
internal class TokenCountingPoller : Poller {
    val added = ArrayList<Int>()
    val removed = ArrayList<Int>()

    override fun add(
        socket: SocketRef,
        token: Int,
    ): PollerAnswer {
        added += token
        return PollerAnswer.Taken
    }

    override fun remove(token: Int) {
        removed += token
    }

    override fun interest(
        token: Int,
        write: WriteInterest,
    ): PollerAnswer = PollerAnswer.Taken

    override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause = WakeCause.Woken

    override fun wake() = Unit

    override fun close() = Unit
}
