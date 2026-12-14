@file:OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readString
import com.ditchoom.buffer.writeString
import com.ditchoom.io.ByteIn
import com.ditchoom.io.ByteOut
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/**
 * A [ByteIn] whose bytes are scripted by the test: each [sends] is one chunk, then the stream [finish]es or [endsWith]
 * an [End]. The read verbs, their guards, unread bytes and deadlines are the real ones ([ChunkedReads]), so code that
 * reads a socket reads this the same way. A wait follows the scheduler the test runs on.
 */
class MemoryByteIn(
    override val readPolicy: Deadline = Deadline.UntilClosed,
) : ByteIn {
    private sealed interface Step {
        class Chunk(
            val bytes: ReadBuffer,
        ) : Step

        class Ends(
            val how: End,
        ) : Step
    }

    private val arrivals = Channel<Step>(Channel.UNLIMITED)
    private var over: End? = null

    private val source =
        object : ChunkReads {
            override suspend fun next(deadline: Duration): Outcome<ReadBuffer> {
                over?.let { return Outcome.failed(it) }
                val step = withTimeoutOrNull(deadline) { arrivals.receive() } ?: return Outcome.failed(DeadlinePassed(0))
                return when (step) {
                    is Step.Chunk -> Outcome.ok(step.bytes)
                    is Step.Ends -> Outcome.failed(step.how.also { over = it })
                }
            }
        }

    @InternalIoApi
    override val scopedReads: ScopedReads = ChunkedReads(source)

    /** The next chunk of the stream. [bytes] are copied: the caller keeps them. */
    fun sends(bytes: ReadBuffer) {
        val copy = BufferFactory.managed().allocate(bytes.remaining().bytes)
        val at = bytes.position()
        copy.write(bytes)
        bytes.position(at)
        copy.resetForRead()
        arrivals.trySend(Step.Chunk(copy))
    }

    /** The next chunk of the stream: [text] in UTF-8. */
    fun sends(text: String) {
        val bytes = BufferFactory.managed().allocate((text.length * MOST_UTF8_PER_CHAR).bytes)
        bytes.writeString(text)
        bytes.resetForRead()
        arrivals.trySend(Step.Chunk(bytes))
    }

    /** After what was sent, the stream finishes in order: [End.PeerFinished]. */
    fun finish() {
        arrivals.trySend(Step.Ends(End.PeerFinished))
    }

    /** After what was sent, the stream ends [how]. */
    fun endsWith(how: End) {
        arrivals.trySend(Step.Ends(how))
    }

    private companion object {
        const val MOST_UTF8_PER_CHAR = 3
    }
}

/**
 * A [ByteOut] that keeps what is sent, in order, for the test to read as [text] or [received]; it can run out of room
 * ([breaksAfter]) as a sink does that fails part way. The send verbs are the real ones ([ScopedSends]).
 */
class MemoryByteOut(
    override val writePolicy: Deadline = Deadline.UntilClosed,
) : ByteOut {
    private val chunks = ArrayList<ReadBuffer>()
    private var budget: Long = Long.MAX_VALUE
    private var breaks: Failure? = null

    @InternalIoApi
    override val scopedSends: ScopedSends =
        ScopedSends { bytes, _ ->
            val taking = minOf(bytes.remaining().toLong(), budget).toInt()
            if (taking > 0) {
                val copy = BufferFactory.managed().allocate(taking.bytes)
                val limit = bytes.limit()
                bytes.setLimit(bytes.position() + taking)
                copy.write(bytes)
                bytes.setLimit(limit)
                copy.resetForRead()
                chunks += copy
                budget -= taking
            }
            if (bytes.hasRemaining()) Outcome.failed(breaks ?: End.WeClosed(com.ditchoom.outcome.EndCode.None)) else Outcome.Ok
        }

    /** After [count] more bytes, a send takes what fits and fails with [how]. */
    fun breaksAfter(
        count: ByteCount,
        how: Failure,
    ) {
        budget = count.inWholeBytes
        breaks = how
    }

    /** Everything sent so far, as UTF-8 text. */
    val text: String
        get() {
            val total = chunks.sumOf { it.remaining() }
            val all = received
            return all.readString(total)
        }

    /** Everything sent so far, as one new buffer ready to read. */
    val received: ReadBuffer
        get() {
            val total = chunks.sumOf { it.remaining() }
            val all = BufferFactory.managed().allocate(total.bytes)
            for (chunk in chunks) {
                val at = chunk.position()
                all.write(chunk)
                chunk.position(at)
            }
            all.resetForRead()
            return all
        }
}
