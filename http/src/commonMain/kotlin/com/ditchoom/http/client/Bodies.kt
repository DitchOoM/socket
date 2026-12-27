package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.utf8Size
import com.ditchoom.buffer.writeText
import com.ditchoom.http.ExperimentalHttpApi

/**
 * Turns a response's content into a [T]. Chosen per type when the API is processed (never looked up at run time) and
 * run on the caller's dispatcher, or off it when that is a main thread.
 */
@ExperimentalHttpApi
public fun interface BodyDecoder<out T : Any> {
    /**
     * [content], position to limit, is the whole content, borrowed for this call only: answer a value that does not
     * refer to it, in buffers from [buffers] (the client's) when it needs any. To refuse content that is not a [T], throw
     * an [IllegalArgumentException] (kotlinx-serialization's `SerializationException` is one) or a codec's
     * `DecodeException`: the call fails with [com.ditchoom.http.Undecodable.WrongFormat] holding it. Anything else thrown is a bug
     * here, and the call fails with `End.Threw` holding it.
     */
    public fun decode(
        content: ReadBuffer,
        buffers: BufferFactory,
    ): T
}

/**
 * Writes a [T] as a request's content, typed by [contentType].
 *
 * An app implements this interface (how its own type becomes a request body), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalHttpApi
public interface BodyEncoder<in T> {
    /** The Content-Type field value this encoder writes. */
    public val contentType: String

    /**
     * [value] as bytes, position to limit, that the call owns until it ends (and sends again on a retry), in a buffer
     * from [buffers] (the client's) when it needs one. When this throws, what it allocated from [buffers] is freed by the call.
     */
    public fun encode(
        value: T,
        buffers: BufferFactory,
    ): ReadBuffer
}

/** The codecs every API has without a library: raw bytes, UTF-8 text, nothing. */
@ExperimentalHttpApi
public object Bodies {
    /** The content as bytes the caller owns: one copy out of the connection's memory. */
    public val Bytes: BodyDecoder<ReadBuffer> =
        BodyDecoder { content, buffers ->
            val owned = buffers.allocate(content.remaining().bytes)
            owned.write(content)
            owned.resetForRead()
            owned
        }

    /** The content as UTF-8 text; an ill-formed sequence the server sent becomes U+FFFD, as a browser decodes it. */
    public val Text: BodyDecoder<String> = BodyDecoder { content, _ -> content.readText(content.remaining(), Utf8.Lenient) }

    /** The content read and dropped: a method returning `Unit`. */
    public val Discard: BodyDecoder<Unit> = BodyDecoder { _, _ -> }

    /** Bytes sent as they are, typed [contentType]. */
    public fun bytes(contentType: String): BodyEncoder<ReadBuffer> = BytesEncoder(contentType)

    /** Text sent as UTF-8, typed [contentType]. */
    public fun text(contentType: String): BodyEncoder<String> = TextEncoder(contentType)

    /** `application/octet-stream` bytes. */
    public val OctetStream: BodyEncoder<ReadBuffer> = BytesEncoder("application/octet-stream")

    /** `text/plain; charset=utf-8` text. */
    public val PlainText: BodyEncoder<String> = TextEncoder("text/plain; charset=utf-8")

    private class BytesEncoder(
        override val contentType: String,
    ) : BodyEncoder<ReadBuffer> {
        override fun encode(
            value: ReadBuffer,
            buffers: BufferFactory,
        ): ReadBuffer {
            // Of a pooled buffer the slice holds a share, which the call gives back when it is over. Of a received piece it holds nothing and is
            // good for as long as the piece is held.
            val view = value.slice()
            if (buffers is EncoderMemory) buffers.note(view)
            return view
        }

        override fun toString(): String = "Bodies.bytes($contentType)"
    }

    private class TextEncoder(
        override val contentType: String,
    ) : BodyEncoder<String> {
        override fun encode(
            value: String,
            buffers: BufferFactory,
        ): ReadBuffer {
            val out = buffers.allocate(value.utf8Size().bytes)
            out.writeText(value)
            out.resetForRead()
            return out
        }

        override fun toString(): String = "Bodies.text($contentType)"
    }
}
