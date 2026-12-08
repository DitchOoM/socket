package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.Gone
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.core.conn.ConnWork
import com.ditchoom.socket.quic.core.conn.Inside
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.stream.QUICHE_ERR_DONE
import com.ditchoom.socket.quic.core.stream.QUICHE_ERR_STREAM_STOPPED
import com.ditchoom.socket.quic.core.stream.Retry
import com.ditchoom.socket.quic.core.stream.Sender
import com.ditchoom.socket.quic.core.stream.Side
import com.ditchoom.socket.quic.core.stream.StreamTable
import com.ditchoom.socket.quic.core.stream.Streams
import com.ditchoom.socket.quic.core.stream.Waiter
import com.ditchoom.socket.quic.core.stream.WriteEnd
import com.ditchoom.socket.quic.core.stream.code
import com.ditchoom.socket.quic.core.stream.peer
import com.ditchoom.socket.quic.core.stream.sender

/**
 * Inside: hands quiche what waits in [outbox], in order, then our FIN when it was asked for; parks as the stream's
 * writer when quiche can take nothing.
 */
internal class OutboxFeed(
    private val outbox: SendOutbox,
) : ConnWork(),
    Waiter {
    private val stream: QuicStreamId get() = outbox.stream

    override fun run(inside: Inside) {
        outbox.fed()
        when (drain(inside.streams)) {
            Retry.Again -> inside.streams.entry(stream).parkWriter(this)
            Retry.Settled -> Unit
        }
    }

    override fun retry(table: StreamTable): Retry = drain(table)

    override fun connectionEnded(end: ConnEnd) = outbox.over(Gone.ConnectionEnded(publicEndOf(end)))

    override fun gone(end: ConnEnd) = connectionEnded(end)

    private fun drain(table: StreamTable): Retry {
        when (outbox.loopEnters()) {
            GateEntry.In -> Unit
            GateEntry.Closed -> return Retry.Settled
        }
        try {
            return drainInside(table)
        } finally {
            outbox.loopLeaves()
        }
    }

    private fun drainInside(table: StreamTable): Retry {
        when (outbox.stateNow()) {
            is OutboxState.ResetHere, is OutboxState.Over, is OutboxState.FinTaken -> return letGo()
            is OutboxState.Open, is OutboxState.FinishAsked -> Unit
        }
        val send =
            when (val sender = table.sender()) {
                is Streams.Open -> sender.send
                is Sender.Refused -> {
                    outbox.over(Gone.ConnectionEnded(publicEndOf(sender.why.end())))
                    return Retry.Settled
                }
            }
        val pressed = outbox.pressed()
        var took = false
        while (true) {
            val waiting = outbox.headPiece()
            val sent = outbox.headAt()
            val now = outbox.stateNow()
            if (waiting == 0) {
                if (stepEnd(now, sent, 0) == WriteEnd.More) return Retry.Settled.also { outbox.drained(Drain.KeptUp, pressed) }
                val step = send.send(stream, 0L, 0, WriteEnd.Finish)
                val code = step.code()
                return when {
                    code >= 0 -> finTaken(table)
                    code == QUICHE_ERR_DONE -> blocked(table, pressed, took)
                    else -> refused(table, code, step.peer())
                }
            }
            val last = stepEnd(now, sent, waiting)
            val step = send.send(stream, outbox.headAddress(), waiting, last)
            val code = step.code()
            when {
                code > 0 -> {
                    outbox.handed(code)
                    took = true
                    if (last == WriteEnd.Finish && code == waiting) return finTaken(table)
                    if (code < waiting) return blocked(table, pressed, took)
                }
                code == 0 || code == QUICHE_ERR_DONE -> return blocked(table, pressed, took)
                else -> return refused(table, code, step.peer())
            }
        }
    }

    private fun blocked(
        table: StreamTable,
        pressed: Boolean,
        took: Boolean,
    ): Retry {
        // Stuck is quiche taking nothing at all: one that took part of it is full for now, as a busy path is.
        if (!took) outbox.drained(Drain.Stuck, pressed)
        table.wantWritable(stream)
        return Retry.Again
    }

    /** The sender waiting for the FIN is woken once the drain left, so the queue's memory is back in the pool first. */
    private fun finTaken(table: StreamTable): Retry {
        outbox.finTaken()
        table.sendEnded(stream, Side.Finished)
        return letGo()
    }

    private fun refused(
        table: StreamTable,
        code: Int,
        peer: QuicAppErrorCode,
    ): Retry {
        // quiche answers a peer's STOP_SENDING as a stopped stream; any other refusal of an open stream's bytes is
        // the stream gone the same way, so both read as the peer stopping it.
        if (code == QUICHE_ERR_STREAM_STOPPED) table.stopped(stream)
        outbox.over(Gone.PeerStopped(peer))
        return Retry.Settled
    }

    /** Nothing more goes: the queue's memory goes back to the pool. */
    private fun letGo(): Retry {
        outbox.letGo()
        return Retry.Settled
    }
}
