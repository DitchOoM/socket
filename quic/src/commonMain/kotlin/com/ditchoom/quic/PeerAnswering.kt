package com.ditchoom.quic

import com.ditchoom.outcome.Value
import kotlin.time.TimeMark

/** Whether a connection's peer answers what it is asked: [QuicConnection.answering]. */
sealed interface PeerAnswering {
    /** Nothing is overdue. So it is too while nothing was asked: a connection on which nobody sends does not ask. */
    data object Yes : PeerAnswering

    /**
     * The peer does not answer over [path], [since] when it was asked and has not: several asks are open, the first for at least two seconds and longer where answers
     * usually take longer; after four seconds one more ask is enough. A peer that said it may hold an acknowledgement for longer has that time. An application can show that now; the connection ends only at its idle timeout.
     *
     * A connection that moves meanwhile and is not answered there either says so again, of the path it is on then, [since] the same first question.
     *
     * Nothing is lost yet, and nothing has to be done. The streams stay, what is sent waits and goes out again, and another network or port is tried as
     * [ClientMigration] says. The first answer of the peer, on whichever path, ends it. When a second path that is ready takes over ([QuicMultipath]) this does
     * not come at all.
     */
    @Value
    class NotSince(
        val since: TimeMark,
        val path: QuicPathEnds,
    ) : PeerAnswering {
        override fun toString(): String = "NotSince(path=$path, for ${since.elapsedNow()})"
    }

    /**
     * This end does not watch for it: a server, whose clients move between networks by themselves, and a client that does not move by itself ([ClientMigration]), rides
     * a channel it was lent, or was told of no network. An idle timeout or a deadline on a read tells.
     */
    data object NotWatched : PeerAnswering
}
