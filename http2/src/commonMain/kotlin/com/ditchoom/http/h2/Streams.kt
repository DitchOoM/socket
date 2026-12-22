package com.ditchoom.http.h2

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Outlet

/** Which end of the connection an [H2Link] is: it differs in the preface it writes and reads and in what a peer's setting may say. */
internal enum class H2Role { Client, Server }

/**
 * What the stream table above an [H2Link] decides: the rules of one role (RFC 9113 §5.1 states, §8 messages), as the link reads
 * frames. The link owns what is the connection's (frames' framing, SETTINGS, PING, GOAWAY, the connection window, HPACK,
 * the closed-stream ring); a frame about a stream is the stream table's. A step is [H2Link.STEP_ON], [H2Link.STEP_MORE] or
 * [H2Link.STEP_FAILED], as the link reports a failed connection.
 */
internal interface H2Streams {
    /** A stream this side has no state for yet, or never will (RFC 9113 §5.1, idle). */
    fun isIdle(stream: Int): Boolean

    /** A HEADERS frame for [stream] began: the reply to a frame on a stream that is closed (§5.1); its block is still decoded after. */
    fun headersStart(stream: Int): Int

    /** A whole header block (decoded as the connection's HPACK context requires) for [stream]. */
    fun block(
        b: ReadBuffer,
        from: Int,
        to: Int,
        stream: Int,
        flags: Int,
    ): Int

    /** A DATA frame of [length] octets (padding included, [pad] of them) began for [stream]; its octets are read next. */
    fun dataStart(
        stream: Int,
        length: Int,
        padded: Boolean,
        pad: Int,
    ): Int

    /** [n] octets of the frame's content are at the front of [input]: hand them up or drop them. [H2Link.DATA_TAKEN] or [H2Link.DATA_STOPPED]. */
    fun dataBytes(
        input: Inlet,
        n: Int,
    ): Int

    /** The DATA frame ended, with its [flags]. */
    fun dataEnd(flags: Int): Int

    /** A frame the link leaves to the stream rules: RST_STREAM, PRIORITY, PUSH_PROMISE and the unknown. */
    fun frame(
        b: ReadBuffer,
        type: Int,
        flags: Int,
        stream: Int,
        start: Int,
        end: Int,
    ): Int

    /** WINDOW_UPDATE for a stream that is not idle. */
    fun windowUpdate(
        stream: Int,
        increment: Long,
    ): Int

    /** The peer changed its INITIAL_WINDOW_SIZE by [delta] (§6.9.2): every open stream's send window moves; [H2Link.STEP_FAILED] past 2^31-1. */
    fun shiftSendWindows(delta: Long): Int

    /** A GOAWAY named [last]: the streams above it were not processed and end now. How many were cut. */
    fun goAwayCut(last: Int): Int

    /** Takes the octets callers released since the last flush, before the connection's own credit is written. */
    fun collectCredit()

    /** The control frames the streams owe (RST_STREAM, stream WINDOW_UPDATE); false when [out] has no room yet. */
    fun writeControl(out: Outlet): Boolean

    /** Heads and content, in stream order. */
    fun writeStreams(out: Outlet)

    /** Streams not yet over. */
    fun active(): Int

    /** Every stream ends with [end]. */
    fun endAll(end: End)

    /**
     * The RST_STREAMs this side owes for requests it refused or answered with 431, at most: the link holds reading at a HEADERS frame
     * while that many wait, as it does for the PINGs and SETTINGS owed, so a burst of refusals in one read is written out, not fatal.
     */
    fun owedRefusals(): Int = 0

    /** The highest stream id this side accepted: a GOAWAY's last-stream-id (0 when it opened every stream itself). */
    fun lastStreamId(): Int
}
