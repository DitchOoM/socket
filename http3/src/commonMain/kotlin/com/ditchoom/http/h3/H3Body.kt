package com.ditchoom.http.h3

import com.ditchoom.io.ByteIn
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.chunk.ChunkReads

/**
 * A message body as a [ByteIn], over the pieces its request stream delivers: every verb a socket read has, and the end of
 * the body is [com.ditchoom.outcome.End.PeerFinished]. The bytes a read lends are the stream reader's own.
 */
@OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)
internal class H3Body(
    chunks: ChunkReads,
) : ByteIn {
    override val readPolicy: Deadline = Deadline.UntilClosed

    @InternalIoApi
    override val scopedReads: ScopedReads = ChunkedReads(chunks)
}
