@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.testkit.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.MessageContent
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Put

/** Pieces of request content whose release is counted: how many were made, and whether any was freed twice. */
public class TrackedPieces {
    private var made = 0
    private var freed = 0
    private var twice = 0

    /** Pieces made and not yet freed. */
    public val out: Int get() = made - freed

    /** Pieces freed more than once. */
    public val freedTwice: Int get() = twice

    /** [text] (Latin-1) as owned segments whose release this counts. */
    public fun segments(text: String): ByteSegments {
        val buffer = BufferFactory.managed().allocate(maxOf(1, text.length).bytes)
        for (c in text) buffer.writeByte(c.code.toByte())
        buffer.resetForRead()
        made++
        return byteSegmentsOfChunk(Counted(buffer))
    }

    private inner class Counted(
        private val delegate: PlatformBuffer,
    ) : PlatformBuffer by delegate,
        CloseableBuffer,
        BufferWrapper {
        private var isFree = false

        override fun wrapped(): PlatformBuffer = delegate

        override val isFreed: Boolean get() = isFree

        override fun freeNativeMemory() {
            if (isFree) {
                twice++
                return
            }
            isFree = true
            freed++
            delegate.freeNativeMemory()
        }
    }
}

/**
 * Request content that offers its [pieces] as room allows, but only the first [released] of them until [releaseAll]: the rest are not
 * ready yet, as a sender that has not produced them. Each offer makes its segments from [tracked]; a full outlet gets them back closed.
 */
public class GatedContent(
    private val pieces: List<String>,
    private val tracked: TrackedPieces,
    released: Int = pieces.size,
) : MessageContent {
    private var ready = released
    private var next = 0

    /** Whether the content's end was taken. */
    public var end: ContentEnd = ContentEnd.Open
        private set

    /** Makes every piece ready, as the sender producing the rest. */
    public fun releaseAll() {
        ready = pieces.size
    }

    override fun writeTo(out: ContentOutlet) {
        while (next < ready) {
            val segments = tracked.segments(pieces[next])
            if (out.piece(segments) != Put.Taken) {
                segments.close()
                return
            }
            next++
        }
        if (ready == pieces.size && end == ContentEnd.Open && out.finish(Fields.Empty) == Put.Taken) end = ContentEnd.Finished
    }
}
