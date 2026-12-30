@file:OptIn(EngineApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi

/**
 * A message body as a [ByteIn][com.ditchoom.io.ByteIn], over the pieces its request stream delivers: every verb a socket read has, and the end of
 * the body is [com.ditchoom.outcome.End.PeerFinished]. The bytes a read lends are the stream reader's own; a read that keeps
 * them copies each piece once, into [memory], the connection's injected factory.
 */
@OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.io.ExperimentalIoApi::class)
internal class H3Body(
    chunks: ChunkReads,
    memory: BufferFactory,
    /** The clock the body's bounded reads are measured on: the connection's, the one its [com.ditchoom.quic.WaitEnd]s are made on. */
    clock: Clock,
) : ReceiveStream {
    override val readPolicy: Deadline = Deadline.UntilClosed

    @InternalIoApi
    override val scopedReads: ScopedReads = ChunkedReads(chunks, memory = memory, clock = clock)
}
