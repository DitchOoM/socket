package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.ScopedRead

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
