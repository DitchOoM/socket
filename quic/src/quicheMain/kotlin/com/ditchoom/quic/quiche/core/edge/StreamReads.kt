package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.observe.CallerSide
import com.ditchoom.quic.quiche.core.stream.ReadChunk
import kotlin.concurrent.Volatile

/**
 * The buffer a read holds until it hands it to its caller, already made into the answer the bytes will be:
 * [ReadAnswer.Data]; [None] once handed over or freed.
 */
internal sealed interface Spare {
    data object None : Spare
}

/**
 * What a stream's reads keep between them: how many bytes the next asks for, its reader's (a stream has one reader at
 * a time), and the peer's reset they met, which any thread reads.
 */
@CallerSide
internal class StreamReads {
    var chunk: ReadChunk = ReadChunk.Initial
        private set

    val reset = PeerResetSeen()

    /** The read op this stream's reads run on, or none yet; one that is out is not on it. */
    @Volatile
    private var shelved: ReadShelved = ReadShelved.Empty

    /**
     * A read op that is the caller's alone: the stream's own when it is idle, else, when a read is already out on it, one
     * made for this read. The stream keeps the first it made.
     */
    fun idleOp(
        connection: CoreConnection,
        stream: QuicStreamId,
    ): ReadOp {
        val kept = shelved
        if (kept is ReadOp && kept.claim() == Owned.Got) return kept
        val made = connection.newReadOp(stream, this)
        if (kept is ReadShelved.Empty) shelved = made
        return made
    }

    /** A read that [asked] for its chunk got [got] bytes: the next read's size follows [ReadChunk.after]. */
    fun read(
        asked: ReadChunk,
        got: Int,
    ) {
        chunk = asked.after(asked.bytes, got)
    }
}

/** What a stream's reads keep for the next read: nothing, or a read op of its own that finished. */
internal sealed interface ReadShelved {
    data object Empty : ReadShelved
}
