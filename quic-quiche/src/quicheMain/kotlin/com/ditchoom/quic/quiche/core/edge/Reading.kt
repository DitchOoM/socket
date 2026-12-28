package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.ScopedRead

/** Where a caller's reading of a public stream stands. */
internal sealed interface Reading {
    /** An early stream: its first read waits for the handshake, unless it is marked replay-safe first. */
    data object Gated : Reading

    data object Open : Reading

    /** Where a read begins once no handshake is waited for: the stream's inbox, through which reads go one at a time, or its end. */
    sealed interface Opened : Reading

    /** A read answered that the stream gives no more: [end], which every read after answers too. */
    class AtEnd(
        val end: ScopedRead.End,
    ) : Opened

    companion object {
        /** The end most streams meet, made once. */
        val FINISHED = AtEnd(ScopedRead.End.PeerFinished)
    }

    /** No read is taken any more, for good: a receiver has the stream ([StreamInbox]), or a link has. */
    sealed interface Given : Reading

    /** A link has both directions of the stream. */
    class Linked(
        val stream: LinkedStream,
    ) : Given

    /** [receiver] took the stream after reads went through [inbox], with what they kept. */
    class Received(
        val inbox: ReadInbox,
        val receiver: StreamInbox,
    ) : Reading
}

/** Where reading stands once a read met [end]. */
internal fun atEnd(end: ScopedRead.End): Reading.AtEnd =
    when (end) {
        is ScopedRead.End.PeerFinished -> Reading.FINISHED
        is ScopedRead.End.PeerReset, is ScopedRead.End.ConnectionEnded -> Reading.AtEnd(end)
    }
