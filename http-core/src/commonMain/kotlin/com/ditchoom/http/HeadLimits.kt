package com.ditchoom.http

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.Limit
import com.ditchoom.sansio.Limits

/**
 * The bounds on one head (or one trailer section) a parser reads: its size on the wire and its number of field lines.
 * Narrowed from the session's [Limits] with [within], so a head never exceeds the message bound. Built from [Default]
 * with one `with…` per field.
 */
@ExperimentalHttpApi
public class HeadLimits private constructor(
    /** The bytes of a head from its first octet to its closing empty line, both included. */
    public val maxHeadBytes: ByteCount,
    /** Field lines in one head or one trailer section. */
    public val maxFields: Int,
) {
    /** @throws LimitOutOfRange when [bytes] is less than 16. */
    public fun withMaxHeadBytes(bytes: ByteCount): HeadLimits {
        if (bytes < 16.bytes) throw com.ditchoom.sansio.LimitOutOfRange(HttpLimit.HeadBytes, bytes.inWholeBytes)
        return HeadLimits(bytes, maxFields)
    }

    /** @throws LimitOutOfRange when [fields] is less than one. */
    public fun withMaxFields(fields: Int): HeadLimits {
        if (fields < 1) throw com.ditchoom.sansio.LimitOutOfRange(HttpLimit.FieldCount, fields.toLong())
        return HeadLimits(maxHeadBytes, fields)
    }

    /** These limits with [maxHeadBytes] no larger than the session's message bound. */
    public fun within(limits: Limits): HeadLimits =
        if (limits.maxMessageBytes >= maxHeadBytes) this else HeadLimits(limits.maxMessageBytes.coerceAtLeast(16.bytes), maxFields)

    override fun toString(): String = "HeadLimits(maxHeadBytes=$maxHeadBytes, maxFields=$maxFields)"

    public companion object {
        /** 64 KiB per head, 256 field lines. */
        public val Default: HeadLimits = HeadLimits(64.KiB, 256)
    }
}

/** The HTTP family's own [Limit] ids, in the protocol half (`0x4854_xxxx`, "HT"). */
@ExperimentalHttpApi
public object HttpLimit {
    /** [HeadLimits.maxHeadBytes]. */
    public val HeadBytes: Limit = Limit(0x4854_0001)

    /** [HeadLimits.maxFields]. */
    public val FieldCount: Limit = Limit(0x4854_0002)

    /**
     * The request line passed [HeadLimits.maxHeadBytes] before it ended: the head bound reached inside the request line
     * (RFC 9112 §3: answered 414).
     */
    public val RequestLineBytes: Limit = Limit(0x4854_0005)

    /** The bytes of a head or trailers this side sends: what its own settings or the peer's take. */
    public val SentHeadBytes: Limit = Limit(0x4854_8006)

    /** The bytes of one chunk-size line, extensions included (HTTP/1.1 chunked). */
    public val ChunkLineBytes: Limit = Limit(0x4854_0003)

    /** The bytes of a request's body that its handler has not read ([com.ditchoom.http.server.ServerLimits.unreadBody]). */
    public val UnreadBodyBytes: Limit = Limit(0x4854_0006)

    /** Requests read and not yet answered whole on one connection (HTTP/1.1 pipelining). */
    public val InFlightRequests: Limit = Limit(0x4854_0004)
}
