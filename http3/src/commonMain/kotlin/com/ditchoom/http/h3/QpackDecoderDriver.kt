package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.h3.webtransport.read
import com.ditchoom.http.tell
import com.ditchoom.sansio.Where
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A connection's [QpackDecoder], for the encoder stream's one reader ([applyEncoderInstruction]) and the many coroutines
 * that decode on it ([decodeSection]). A section the decoder leaves blocked waits here, outside the lock, until the
 * insertions it needs are in, its stream is abandoned or the connection ends. What the peer's encoder is owed goes out
 * through [decoderStream].
 */
internal class QpackDecoderDriver(
    private val decoder: QpackDecoder,
    private val decoderStream: QpackDecoderStream,
    // Told of each section that has to wait for the peer's insertions.
    private val watch: HttpWatch = HttpWatch.Off,
    // Suspends until the connection ends and returns that failure, to end a section's wait with it.
    private val connectionEnded: suspend () -> Throwable = { awaitCancellation() },
) {
    // [decoder]'s one caller at a time. Never held across a suspension.
    private val mutex = Mutex()

    // The decoder's insert count, for blocked sections to wait on.
    private val insertCount = MutableStateFlow(InsertCount.ZERO)

    /** [QpackDecoder.blockedStreams], for tests. */
    val blockedStreamCount: Int get() = decoder.blockedStreams

    /** [QpackDecoder.insertCount], for tests. */
    val insertCountValue: InsertCount get() = insertCount.value

    /** Applies one encoder-stream instruction, wakes the sections it unblocks, and tells the peer's encoder of its insertion (RFC 9204 §4.4.3). */
    suspend fun applyEncoderInstruction(instruction: QpackEncoderInstruction) {
        val inserted =
            mutex.withLock {
                decoder.receive(instruction)
                decoder.insertCount.also { insertCount.value = it }
            }
        // Outside the decoder's lock (it does stream I/O), and for every instruction: what inserted nothing has nothing to tell.
        decoderStream.reportInsertsUpTo(inserted)
    }

    /**
     * Decodes the field section in [buffer], which arrived on [streamId], once the insertions it needs are in; if it
     * referenced the table, the peer's encoder is told it was read (RFC 9204 §4.4.1), or, when [stream] was abandoned or the
     * section is not read to its end here, that it is let go (§4.4.2). A wait ends, with the failure, when [stream] is
     * abandoned or the connection ends.
     */
    suspend fun decodeSection(
        buffer: ReadBuffer,
        streamId: Http3StreamId,
        scratchPool: BufferPool?,
        memory: BufferFactory,
        stream: BlockedSection = BlockedSection.Unwatched,
    ): ReceivedSection {
        val sections = stream.sectionsOf(streamId)
        val read =
            when (val first = mutex.withLock { decoder.read(buffer, scratchPool, memory) }) {
                is QpackSectionRead.Read -> first
                is QpackSectionRead.Blocked -> unblock(first, buffer, sections, scratchPool, memory, stream)
            }
        val referencesTable = read.requiredInsertCount > InsertCount.ZERO
        when (read) {
            is QpackSectionRead.Fields -> {
                if (referencesTable) {
                    try {
                        decoderStream.acknowledgeSection(sections, read.requiredInsertCount)
                    } catch (t: Throwable) {
                        // Cut as it waited to be said: nothing else says it once the peer's FIN is read.
                        decoderStream.abandoned(sections)
                        read.section.release()
                        throw t
                    }
                }
                return read.section
            }
            is QpackSectionRead.TooLarge -> {
                // The stream is reset after this, which cancels nothing a second time.
                if (referencesTable) decoderStream.abandoned(sections)
                throw Http3StreamException(read.violation)
            }
        }
    }

    private suspend fun unblock(
        blocked: QpackSectionRead.Blocked,
        buffer: ReadBuffer,
        sections: StreamSections,
        scratchPool: BufferPool?,
        memory: BufferFactory,
        stream: BlockedSection,
    ): QpackSectionRead.Read {
        var section = buffer
        watch.tell { HeadersBlocked(Where.Stream(it, sections.streamId.id), blocked.requiredInsertCount.value) }
        try {
            val wait =
                try {
                    section = stream.detach(buffer)
                    awaitInserts(blocked.requiredInsertCount, stream)
                } catch (t: Throwable) {
                    // Its request was cancelled: a stream whose FIN was read by now tells nobody else.
                    decoderStream.abandoned(sections)
                    throw t
                } finally {
                    decoder.unblocked()
                }
            when (wait) {
                SectionWait.Inserted -> return mutex.withLock { decoder.resume(blocked, section, scratchPool, memory) }
                is SectionWait.Abandoned -> {
                    decoderStream.abandoned(sections)
                    throw wait.why
                }
            }
        } finally {
            if (section !== buffer) section.freeIfNeeded()
        }
    }

    private sealed interface SectionWait {
        data object Inserted : SectionWait

        class Abandoned(
            val why: Throwable,
        ) : SectionWait
    }

    private suspend fun awaitInserts(
        required: InsertCount,
        stream: BlockedSection,
    ): SectionWait =
        coroutineScope {
            val inserted = async { insertCount.first { it >= required } }
            val streamGone = async { stream.awaitAbandoned() }
            val connectionGone = async { connectionEnded() }
            val wait =
                select {
                    inserted.onAwait { SectionWait.Inserted }
                    streamGone.onAwait { SectionWait.Abandoned(it) }
                    connectionGone.onAwait { SectionWait.Abandoned(it) }
                }
            coroutineContext.cancelChildren()
            wait
        }

    /**
     * Who a request stream tells, from its opening on, that its reading ended before its end (reset by the peer, reset or stopped
     * by this side for any reason), so the peer's encoder is told once (RFC 9204 §2.2.2.2). Nobody for a decoder with no table.
     */
    val abandonments: ReceiveAbandoned get() = if (decoder.hasDynamicTable) decoderStream else ReceiveAbandoned.Nobody
}

/**
 * The stream a field section arrived on, as far as a section that has to wait for the encoder stream needs it: a way to
 * keep reading what it will need after the wait, and to learn that the stream will never be read again.
 */
internal interface BlockedSection {
    /**
     * A copy of [section] that outlives the borrow it is read from, and the borrow ended, so the stream can be watched
     * while the section waits. Called once, only for a section that waits.
     */
    fun detach(section: ReadBuffer): ReadBuffer

    /**
     * Suspends until the stream is reset by the peer, or the connection ends under it, and returns that failure. Reads
     * nothing the stream holds: what a later read needs is still there when this is cancelled.
     */
    suspend fun awaitAbandoned(): Throwable

    /** What the peer's encoder is told of this stream, [streamId], in one place however its sections and its reading end. */
    fun sectionsOf(streamId: Http3StreamId): StreamSections = StreamSections(streamId)

    /** A section nothing watches: [detach] keeps [section], and nothing ends the wait but the inserts. */
    object Unwatched : BlockedSection {
        override fun detach(section: ReadBuffer): ReadBuffer = section

        override suspend fun awaitAbandoned(): Throwable = awaitCancellation()
    }
}
