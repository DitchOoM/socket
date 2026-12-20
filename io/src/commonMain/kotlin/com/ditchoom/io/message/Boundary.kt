package com.ditchoom.io.message

import com.ditchoom.io.ExperimentalIoApi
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

/** How the read of one message came to its end: read to the last piece, or cut off before it. */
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
}
