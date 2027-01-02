package com.ditchoom.quic.quiche.core.conn

/**
 * Whether a write collected everything quiche had, quiche's pacer held the rest, or the batch filled first, or it ends
 * the connection: the first datagram found another clock and the response is to end, quiche refused to write
 * ([Egress.refusal]), or quiche refused a queued datagram as no live connection does ([Egress.datagramRefusal]); or the carrying socket is full,
 * and quiche was asked for what leaves from others alone ([SocketFull]). A recording holds the ordinals: a new one goes last.
 */
internal enum class Wrote { All, Paced, BatchFull, ClockMismatch, Refused, DatagramRefused, SocketFull }

/** What a serve left after a write that ended as [this]. */
internal fun Wrote.collected(): Collected =
    when (this) {
        Wrote.All, Wrote.Paced, Wrote.ClockMismatch, Wrote.Refused, Wrote.DatagramRefused -> Collected.Everything
        Wrote.SocketFull -> Collected.HeldBack
        Wrote.BatchFull -> Collected.MoreWaiting
    }
