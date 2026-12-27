package com.ditchoom.http.h3

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi

/**
 * How many of our decoder's insertions the peer's encoder has been told of, by either instruction that tells it
 * (RFC 9204 §2.1.4): an Insert Count Increment, or a Section Acknowledgment, which *implicitly* acknowledges every
 * insertion up to its section's Required Insert Count. So an increment covers only what neither has: a difference, never
 * one per insertion, which counts twice and ends the connection (`QPACK_DECODER_STREAM_ERROR`).
 *
 * Counts what was sent, in the order it was sent: one caller at a time, from before an instruction's send to after it.
 */
@ExperimentalHttpApi
@InternalHttpApi
public class QpackAcknowledgments {
    private var told = InsertCount.ZERO

    /** The instruction that tells the peer of every insertion up to [inserted]; null when it knows (an increment of zero is an error, §4.4.3). */
    public fun incrementTo(inserted: InsertCount): QpackDecoderInstruction.InsertCountIncrement? =
        inserted.advanceFrom(told)?.let { QpackDecoderInstruction.InsertCountIncrement(it) }

    /** An instruction that covers the insertions up to [inserted] was sent. */
    public fun sent(inserted: InsertCount) {
        if (inserted > told) told = inserted
    }
}
