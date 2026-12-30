package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.outcome.End
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.HeldOver
import com.ditchoom.quic.quiche.core.conn.RestedRun

/** What a stream's [StreamInbox] takes from its connection: memory, the loop, a stop, and its handler seat. */
internal interface InboxHost {
    /** Memory for a stream's bytes, had only while there are some: from the connection's factory, or an idle read buffer. */
    fun lentBytes(): LentBytes

    /** The clocks a delivery on the loop is timed on. */
    val clocks: com.ditchoom.io.Clocks

    /** Where a frame is decoded and how long a call on the loop may take. */
    val decodePolicy: com.ditchoom.io.decode.DecodePolicy

    /** Strikes and demotion of the decoders placed on the loop, shared by this connection's streams. */
    val decodePlacement: com.ditchoom.io.decode.DecodeDemotions

    /** A call or decode on the loop overran what it was allowed: counted, and the connection's name for the evidence. */
    fun overranOnLoop(): String

    /** The connection's name in flight evidence. */
    fun overranSession(): String

    /** The connection's counts, which a measured callback adds to. */
    val counts: com.ditchoom.quic.quiche.core.observe.ConnCounts

    /** Any thread: [work] runs inside the connection, on the loop. */
    fun handToLoop(work: ConnWork)

    /** Tells the peer to stop sending on [stream] with [code]; what still arrives is dropped. */
    fun stopReading(
        stream: QuicStreamId,
        code: QuicAppErrorCode,
        why: AbortWhy = AbortWhy.AppAsked,
    )

    /** The receiver of [stream] is done with the connection's handler seat, and nothing more of the stream is anybody's to read. */
    fun receiverLeft(stream: QuicStreamId)

    /** Any thread, after the end: what the end held of [stream] for a reader comes behind the bytes [kept]. */
    fun behind(
        stream: QuicStreamId,
        kept: RestedRun,
    )

    /** Any thread, after the end: how [stream] ended, once every byte of it was read. */
    fun over(stream: QuicStreamId): HeldOver
}

/** How a delivery ends the stream for its receiver, if it does. */
internal sealed interface InboxEnding {
    data object Not : InboxEnding

    class With(
        val end: End,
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

/** Whether a receiver has what the reads before it kept, or is called again once it may ask for that. */
internal enum class TookOver { Yes, Later }

/** What the app wants of a stream it gave a receiver. */
internal enum class InboxWants {
    /** Its bytes and its end. */
    Stream,

    /** It stopped reading. */
    Nothing,
}

/** What a turn on the receiver's lane left. */
internal enum class InboxCall {
    /** The stream goes on: the loop has it again. */
    GoesOn,

    /** The receiver heard the end, the last it is told. */
    Ended,

    /** The receiver threw: it gave the stream up. */
    Threw,
}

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
