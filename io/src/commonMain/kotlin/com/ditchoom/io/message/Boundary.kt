package com.ditchoom.io.message

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Value

/** Where one piece of a message sits in it: the message goes on ([More]) or this piece is its last ([End]). */
@ExperimentalIoApi
enum class Boundary {
    /** More pieces of this message follow. */
    More,

    /** This piece is the message's last. A message of one piece is one [End] piece; the empty message is an empty one. */
    End,
}

/** How the read of one message came to its end: read to the last piece, cut off before it, or out of time while the message goes on. */
@ExperimentalIoApi
sealed interface MessageEnd {
    /** Every piece was read, the last one with [Boundary.End]. */
    data object Whole : MessageEnd

    /**
     * The message never got its last piece: the channel ended first, with [end] ([End.PeerReset], [End.PeerFinished], a
     * [End.Lost], [End.Overrun] when it passed the limit). What was read before is a prefix and never a message; the channel's
     * later reads answer [end] too.
     */
    @Value
    class Cut(
        val end: End,
    ) : MessageEnd

    /**
     * The wait of the call ended before the next piece came, for [why] ([com.ditchoom.outcome.DeadlinePassed]). Nothing is lost and the
     * channel is open: the next receive goes on with this message, after the pieces that were read.
     */
    @Value
    class NotYet(
        val why: DeadlinePassed,
    ) : MessageEnd
}
