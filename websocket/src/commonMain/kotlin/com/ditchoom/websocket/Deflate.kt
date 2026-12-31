package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer

/** One direction's raw deflater (RFC 1951, no zlib header), output into carrier-owned bytes. Lane only. */
internal interface WsDeflater {
    /**
     * Deflates all of [input] (consumed) into [out]; with [flush], ends with a sync flush (`00 00 FF FF`) so everything
     * given so far can be inflated. False when [out] would pass its bound.
     */
    fun deflate(
        input: ReadBuffer,
        out: Growable,
        flush: Boolean,
    ): Boolean

    /** Forgets the window (no context takeover), keeping what it allocated. */
    fun reset()

    fun close()
}

/** The raw inflater of inbound messages, output into carrier-owned bytes. Lane only. */
internal interface WsInflater {
    /** Inflates all of [input] (consumed) into [out]: [INFLATED], [TOO_BIG] past [out]'s bound, or [CORRUPT]. */
    fun inflate(
        input: ReadBuffer,
        out: Growable,
    ): Int

    fun reset()

    fun close()

    companion object {
        const val INFLATED = 0
        const val TOO_BIG = 1
        const val CORRUPT = 2
    }
}

/** A deflater at [level] with a [windowBits] window (9..15; the JVM's is always 15); what it stages in comes from the memory in scope. */
context(memory: BufferFactory)
internal expect fun newDeflater(
    level: Int,
    windowBits: Int,
): WsDeflater

/** An inflater with a 15-bit window, which decodes any smaller one; what it stages in comes from the memory in scope. */
context(memory: BufferFactory)
internal expect fun newInflater(): WsInflater

/** The empty stored block that ends a sync flush; a sender strips it, a receiver appends it (RFC 7692 §7.2). */
internal const val TAIL_LENGTH = 4

/** Whether `[at, at + 4)` of [bytes] is `00 00 FF FF`. */
internal fun isTail(
    bytes: ReadBuffer,
    at: Int,
): Boolean = bytes[at].toInt() == 0 && bytes[at + 1].toInt() == 0 && bytes[at + 2].toInt() == -1 && bytes[at + 3].toInt() == -1
