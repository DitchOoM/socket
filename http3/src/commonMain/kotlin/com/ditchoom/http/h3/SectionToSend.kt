package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.quic.SendEnd

/**
 * An encoded field section, the payload of one HEADERS frame. Whoever has it ends it once: [sendOn] sends it, [release] gives it up.
 *
 * What a section references in the QPACK dynamic table is held until the peer acknowledges the section or cancels its stream (RFC 9204
 * §2.1.1), and a peer says neither of a section it never got. So a section no byte of which reached the stream's send queue lets go of it
 * here ([neverSent]). One that was queued is its stream's from there: it may arrive even when its write then fails, on our FIN say, and the
 * peer lets go of it, or the stream is over before QUIC had a byte of it, and the stream tells the encoder ([SectionStream.carries]).
 */
internal open class SectionToSend(
    internal val payload: ReadBuffer,
) {
    private var reach = Reach.Here

    private enum class Reach { Here, Queued }

    /** The encoder that remembers this section, when it references the dynamic table. */
    internal open val rememberedBy: SectionsEncoder get() = SectionsEncoder.None

    /** The frame of this section is in the stream's send queue, whole; QUIC may not have it yet. The frame encoder's to say. */
    internal fun queued() {
        reach = Reach.Queued
    }

    /**
     * Sends this section as a HEADERS frame on [stream], and ends it whatever comes of that; [SectionStream.sendSection] says what it raises. A head or trailers wait as the stream's own policy says: no caller gives one a bound. Inline, so
     * it runs in its caller's one frame: a function of its own is a continuation more for each head and trailers.
     */
    suspend inline fun sendOn(
        stream: SectionStream,
        end: SendEnd,
    ) {
        stream.carries(rememberedBy)
        try {
            stream.sendSection(this, end)
        } finally {
            release()
        }
    }

    /** Gives the section up. Never suspends. */
    fun release() {
        payload.freeIfNeeded()
        when (reach) {
            Reach.Here -> neverSent()
            Reach.Queued -> Unit
        }
    }

    /** The peer will never hear of this section. A static one holds nothing. */
    protected open fun neverSent() = Unit
}

/** The stream a field section goes out on, as its codec sees it. */
internal interface SectionStream {
    /** Sections [encoder] remembers go out on this stream from here on. Said before the first is queued, so an end of the stream that follows knows. */
    fun carries(encoder: SectionsEncoder)

    /** Sends [section] as a HEADERS frame, for [SectionToSend.sendOn], which ends the section too. Raises what a write on the stream raises. */
    suspend fun sendSection(
        section: SectionToSend,
        end: SendEnd,
    )
}

/** Who remembers what the field sections sent on a stream reference, and is told how the stream ends. Neither call suspends; any thread makes them. */
internal interface SectionsEncoder {
    /** [stream] is over and QUIC had no byte of what was queued on it: the peer hears of none of its sections. */
    fun neverReached(stream: Http3StreamId)

    /** No section is encoded for [stream] any more. */
    fun streamOver(stream: Http3StreamId)

    /** The static table alone: nothing to remember. */
    object None : SectionsEncoder {
        override fun neverReached(stream: Http3StreamId) = Unit

        override fun streamOver(stream: Http3StreamId) = Unit
    }
}
