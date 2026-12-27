package com.ditchoom.io.decode

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.HeldBytes
import com.ditchoom.io.containedAppThrow

/**
 * One reusable look at the bytes a stream holds, for the code that must find a frame's size on the connection's thread
 * without allocating: a [FrameDetector] peeks through it, and it answers a plain number. Made once for a stream; any
 * thread that has the stream's reading turn may use it.
 */
@InternalIoApi
class FrameLook {
    private var view: HeldBytes? = null

    /**
     * The total size the frame at [bytes]' position declares, `-1` when [framing] needs more bytes to say, cannot say, or
     * throws (the reading side finds out which, with the whole frame in hand).
     */
    fun declaredBytes(
        bytes: ReadBuffer,
        framing: FrameDetector,
    ): Long {
        val look = view?.also { it.rebind(bytes) } ?: HeldBytes(bytes).also { view = it }
        val framed =
            try {
                framing.frameSize(look)
            } catch (thrown: Throwable) {
                containedAppThrow(thrown)
                return NOT_DECLARED
            }
        return framed.foldTotal(declared = { it }, needsMoreData = { NOT_DECLARED }, unframed = { NOT_DECLARED })
    }

    /** The size of the whole frame at [bytes]' position when all of it is held and within [bound], else `-1`. */
    fun wholeBytes(
        bytes: ReadBuffer,
        framing: FrameDetector,
        bound: Int,
    ): Int {
        val total = declaredBytes(bytes, framing)
        return if (total in 1..minOf(bytes.remaining().toLong(), bound.toLong())) total.toInt() else NOT_DECLARED.toInt()
    }

    companion object {
        const val NOT_DECLARED: Long = -1L
    }
}

/**
 * The value a decoder returned, kept as an [Any] while it crossed from the thread that decoded it to the one that asked: handed
 * back at the decoder's own type. Only a value this [Decoder] returned is ever passed.
 */
@InternalIoApi
@Suppress("UNCHECKED_CAST")
fun <T> Decoder<T>.decodedAs(decoded: Any): T = if (decoded === NullDecoded) null as T else decoded as T

/** What a decoder that returned null is kept as while it crosses threads: see [decodedAs] and [keptAcross]. */
private object NullDecoded

/** [decoded], as the one non-null object [decodedAs] turns back into it. */
@InternalIoApi
fun Decoder<*>.keptAcross(decoded: Any?): Any = decoded ?: NullDecoded
