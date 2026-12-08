package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.core.conn.ConnWork
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.stream.Side
import com.ditchoom.socket.quic.core.stream.StreamTable

/** What a stream's [StreamInbox] takes from its connection: memory, the loop, a stop, and its handler seat. */
internal interface InboxHost {
    /** The pool the inbox's buffer comes from. */
    val pool: StreamMemory

    /** Any thread: [work] runs inside the connection, on the loop. */
    fun handToLoop(work: ConnWork)

    /** Tells the peer to stop sending on [stream] with [code]; what still arrives is dropped. */
    fun stopReading(
        stream: QuicStreamId,
        code: QuicAppErrorCode,
    )

    /** The receiver is done with the connection's handler seat. */
    fun receiverLeft()
}

/** How a delivery ends the stream for its receiver, if it does. */
internal sealed interface InboxEnding {
    data object Not : InboxEnding

    class With(
        val end: ScopedRead.End,
    ) : InboxEnding
}

/** What read a stream before its receiver took it. */
internal sealed interface InboxBefore {
    data object Nothing : InboxBefore

    /** Reads did, through [inbox], which may keep bytes their blocks left and may have met the stream's end. */
    class Reads(
        val inbox: ReadInbox,
    ) : InboxBefore
}

/** The receiver never came to be: the reads before it have the stream again. */
internal fun unpass(before: InboxBefore) =
    when (before) {
        is InboxBefore.Reads -> before.inbox.unpass()
        is InboxBefore.Nothing -> Unit
    }

/** Who has an inbox's bytes, and whether its receiver still has to hear the connection's end. */
internal sealed interface InboxTurn {
    /** The loop: no delivery is out. */
    data object Loops : InboxTurn

    /** The lane: a delivery is out. */
    data object Lanes : InboxTurn

    /** The lane, and the connection ended meanwhile: the delivery's end tells the receiver [end]. */
    class LanesLast(
        val end: ScopedRead.End,
    ) : InboxTurn

    /** Nobody: the receiver heard the end, or threw. The buffer went back. */
    data object Over : InboxTurn
}

/** Whether a receiver returned from its call or threw out of it. */
internal enum class InboxReturned { No, Yes }

/** Whether held bytes are offered again at once, or wait for new bytes or send room. */
internal enum class InboxPace {
    /** Held bytes, if any, go with the next delivery. */
    Moving,

    /** The last call took none of what it was offered: held bytes wait for new bytes or send room. */
    Stalled,

    /** A call is out: send room made now is kept for its end. */
    InCall,

    /** Send room was made while a call was out: the call's end offers held bytes again even if it took none. */
    RoomInCall,
}

/**
 * Inside: reads what quiche holds for [stream] into [address], at most [room] bytes, and says how many; the end the stream
 * gave, if it gave one, goes to [ended].
 */
internal inline fun StreamTable.recvInto(
    stream: QuicStreamId,
    address: Long,
    room: Int,
    ended: (InboxEnding) -> Unit,
): Int =
    io.recv(stream, address, room).fold(
        more = { it },
        last = { read ->
            entry(stream).finished()
            ended(InboxEnding.With(ScopedRead.End.PeerFinished))
            read
        },
        nothingYet = { 0 },
        gone = {
            ended(InboxEnding.With(ScopedRead.End.ConnectionEnded(publicEndOf(ConnEnd.Released))))
            0
        },
        reset = { code ->
            entry(stream).receiveEnded(Side.Reset(code))
            ended(InboxEnding.With(ScopedRead.End.PeerReset(code)))
            0
        },
        // quiche refused the read of an open stream: nothing more comes on it.
        error = {
            ended(InboxEnding.With(ScopedRead.End.ConnectionEnded(publicEndOf(ConnEnd.Released))))
            0
        },
    )
