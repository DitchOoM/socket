package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.utf8Size
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpFailure

/**
 * Turns a response's content into a [T]. Chosen per type when the API is processed (never looked up at run time) and
 * run on the caller's dispatcher, or off it when that is a main thread.
 */
@ExperimentalHttpApi
public fun interface BodyDecoder<out T> {
    /**
     * [content], position to limit, is the whole content, borrowed for this call only: answer a value that does not
     * refer to it. A throw is the call's `HttpFailure.Rejected.Undecodable`.
     */
    public fun decode(content: ReadBuffer): T
}

/** Writes a [T] as a request's content, typed by [contentType]. */
@ExperimentalHttpApi
public interface BodyEncoder<in T> {
    /** The Content-Type field value this encoder writes. */
    public val contentType: String

    /** [value] as bytes, position to limit, that the call owns until it ends (and sends again on a retry). */
    public fun encode(value: T): ReadBuffer
}

/** The codecs every API has without a library: raw bytes, UTF-8 text, nothing. */
@ExperimentalHttpApi
public object Bodies {
    /** The content as bytes the caller owns: one copy out of the connection's memory. */
    public val Bytes: BodyDecoder<ReadBuffer> =
        BodyDecoder { content ->
            val owned = BufferFactory.managed().allocate(content.remaining())
            owned.write(content)
            owned.resetForRead()
            owned
        }

    /** The content as UTF-8 text. */
    public val Text: BodyDecoder<String> = BodyDecoder { content -> content.readString(content.remaining()) }

    /** The content read and dropped: a method returning `Unit`. */
    public val Discard: BodyDecoder<Unit> = BodyDecoder { }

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
        override fun encode(value: ReadBuffer): ReadBuffer = value.slice()

        override fun toString(): String = "Bodies.bytes($contentType)"
    }

    private class TextEncoder(
        override val contentType: String,
    ) : BodyEncoder<String> {
        override fun encode(value: String): ReadBuffer {
            val out = BufferFactory.managed().allocate(value.utf8Size())
            out.writeString(value)
            out.resetForRead()
            return out
        }

        override fun toString(): String = "Bodies.text($contentType)"
    }
}

/**
 * Decodes this failure's body with [decoder]: an API's own error type, read only when the caller asks. [content] is
 * not consumed, so it can be read again.
 */
@ExperimentalHttpApi
public fun <E> HttpFailure.Answered.body(decoder: BodyDecoder<E>): E = decoder.decode(content.slice())
