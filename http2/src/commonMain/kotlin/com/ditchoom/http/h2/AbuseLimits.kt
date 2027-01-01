package com.ditchoom.http.h2

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.sansio.LimitOutOfRange

/**
 * How often a peer may do something that costs its server more than it costs the peer (RFC 9113 §10.5): a token bucket of [Bucket.burst]
 * events that refills [Bucket.perSecond] a second on the connection's clock, or no bound at all. Sealed: a `when` needs no `else`.
 */
@ExperimentalHttpApi
public sealed interface H2Rate {
    /** Any number of events: the connection is not guarded against this one. */
    public object Unlimited : H2Rate {
        override fun toString(): String = "H2Rate.Unlimited"
    }

    /** [burst] events at once (the bucket starts full), refilled at [perSecond] each second; an event with the bucket empty trips the limit. */
    public class Bucket(
        public val burst: Int,
        public val perSecond: Int,
    ) : H2Rate {
        init {
            if (burst < 1) throw LimitOutOfRange(H2Limit.RateBurst, burst.toLong())
            if (perSecond < 1) throw LimitOutOfRange(H2Limit.RateRefill, perSecond.toLong())
        }

        override fun equals(other: Any?): Boolean = other is Bucket && other.burst == burst && other.perSecond == perSecond

        override fun hashCode(): Int = 31 * burst + perSecond

        override fun toString(): String = "H2Rate.Bucket(burst=$burst, perSecond=$perSecond)"
    }
}

/** How many of something one header block may carry: [AtMost] a number, or [Unlimited] (the block's byte bound still holds). */
@ExperimentalHttpApi
public sealed interface H2Count {
    /** As many as the block's bytes allow. */
    public object Unlimited : H2Count {
        override fun toString(): String = "H2Count.Unlimited"
    }

    /** At most [count]; the one after trips the limit. */
    public class AtMost(
        public val count: Int,
    ) : H2Count {
        init {
            if (count < 1) throw LimitOutOfRange(H2Limit.Continuations, count.toLong())
        }

        override fun equals(other: Any?): Boolean = other is AtMost && other.count == count

        override fun hashCode(): Int = count

        override fun toString(): String = "H2Count.AtMost($count)"
    }
}

/**
 * What a stream that ended (the peer reset it, or a rule did) still costs its connection: the place it holds in the stream table.
 * The rapid-reset attack (CVE-2023-44487) opens and resets streams faster than their handlers stop, so a table that frees the place at the
 * reset lets the handlers pile up behind it.
 */
@ExperimentalHttpApi
public sealed interface ResetAccounting {
    /** The place is free once the stream is over, whatever its handler is still doing. */
    public object OnReset : ResetAccounting {
        override fun toString(): String = "ResetAccounting.OnReset"
    }

    /**
     * The place stays taken until the stream is over and [H2Server.handlerReturned] was told its handler is done (Go's fix for
     * CVE-2023-44487): handlers running at once never pass the table's size, however fast streams are reset.
     */
    public object UntilHandlerReturns : ResetAccounting {
        override fun toString(): String = "ResetAccounting.UntilHandlerReturns"
    }
}

/**
 * The bounds of one HTTP/2 server connection against peers that cost more than they pay (RFC 9113 §10.5, the 2019 floods, rapid reset,
 * "MadeYouReset", the 2024 CONTINUATION flood). Every counter runs on the connection's own clock. A bound passed ends the connection with
 * GOAWAY(ENHANCE_YOUR_CALM) and an [H2Flooded] fact, except where a field says otherwise. Built from [Default] with one `with…` per field.
 *
 * | Bound | Default | Others |
 * |---|---|---|
 * | [resets] | 200 at once, 33 a second | Netty: 200 per 30 s; nghttp2: burst 1000, 33 a second (then GOAWAY INTERNAL_ERROR) |
 * | [resetAccounting] | until the handler returned | Go: since 1.21.3 (queued handlers; ENHANCE_YOUR_CALM past 4 x max streams) |
 * | [emptyFrames] | 100 at once, 100 a second | Netty: 2 in a row |
 * | [priorityFrames] | 100 at once, 50 a second | Go and nghttp2 process them |
 * | [continuations] | 16 a block | nghttp2: 8 |
 * | [owedControl] | 16 PONGs and 16 SETTINGS ACKs | Netty and Go: 10 000 queued, then fail; nghttp2: 1 000 |
 * | [minDataFrame], [smallFrames] | 1 KiB; 32 at once, 8 a second | none |
 *
 * Others' figures read from source 2026-12-21: Netty 4.1.115.Final `AbstractHttp2ConnectionHandlerBuilder` (RST 200 per 30 s, 2 empty frames) and
 * `Http2CodecUtil` (10 000 control frames); nghttp2 v1.64.0 `lib/nghttp2_session.h` (reset burst 1000, rate 33, `MAX_OBQ_FLOOD_ITEM` 1000,
 * continuations 8); Go `golang.org/x/net` v0.30.0 `http2/server.go` (`maxQueuedControlFrames` 10 000, `too_many_early_resets`) and the
 * `net/http` bundle in go1.21.3 (the queue of unstarted handlers is absent in go1.21.2).
 */
@ExperimentalHttpApi
public class H2AbuseLimits private constructor(
    /**
     * Peer RST_STREAMs of streams whose handler started (rapid reset), and the RST_STREAMs this side sends for the peer's malformed
     * frames and requests ("MadeYouReset"): one bucket. Empty: GOAWAY(ENHANCE_YOUR_CALM).
     */
    public val resets: H2Rate,
    /** Whether a stream's place is held until its handler returned. */
    public val resetAccounting: ResetAccounting,
    /**
     * Zero-length DATA without END_STREAM, and zero-length HEADERS or CONTINUATION fragments (CVE-2019-9518); and the header blocks that nobody
     * gets: over 1 KiB decoded on a stream that is over, over 16 KiB of a request that is refused.
     */
    public val emptyFrames: H2Rate,
    /** PRIORITY frames, which this side reads and ignores (CVE-2019-9513). */
    public val priorityFrames: H2Rate,
    /** CONTINUATION frames after one HEADERS, empty ones included (CVE-2024-27316). */
    public val continuations: H2Count,
    /** The PING answers and SETTINGS ACKs one connection owes at most; at the bound it stops reading until they are written (CVE-2019-9512, 9515, 9517). */
    public val owedControl: Int,
    /** The smallest DATA frame written without cost while more is waiting: a smaller one (a peer's window opened a little at a time) is a [smallFrames] event (CVE-2019-9511). */
    public val minDataFrame: ByteCount,
    /** DATA frames below [minDataFrame] while more waits: with the bucket empty, the write waits for a larger window instead (for as long as the server's `ServerWaits.write` lets it). */
    public val smallFrames: H2Rate,
) {
    public fun withResets(rate: H2Rate): H2AbuseLimits = copy(resets = rate)

    public fun withResetAccounting(accounting: ResetAccounting): H2AbuseLimits = copy(resetAccounting = accounting)

    public fun withEmptyFrames(rate: H2Rate): H2AbuseLimits = copy(emptyFrames = rate)

    public fun withPriorityFrames(rate: H2Rate): H2AbuseLimits = copy(priorityFrames = rate)

    public fun withContinuations(count: H2Count): H2AbuseLimits = copy(continuations = count)

    /** @throws LimitOutOfRange when [frames] is less than one. */
    public fun withOwedControl(frames: Int): H2AbuseLimits {
        if (frames < 1) throw LimitOutOfRange(H2Limit.OwedControl, frames.toLong())
        return copy(owedControl = frames)
    }

    /** @throws LimitOutOfRange when [bytes] is less than one. */
    public fun withMinDataFrame(bytes: ByteCount): H2AbuseLimits {
        if (bytes < 1.bytes) throw LimitOutOfRange(H2Limit.MinDataFrame, bytes.inWholeBytes)
        return copy(minDataFrame = bytes)
    }

    public fun withSmallFrames(rate: H2Rate): H2AbuseLimits = copy(smallFrames = rate)

    private fun copy(
        resets: H2Rate = this.resets,
        resetAccounting: ResetAccounting = this.resetAccounting,
        emptyFrames: H2Rate = this.emptyFrames,
        priorityFrames: H2Rate = this.priorityFrames,
        continuations: H2Count = this.continuations,
        owedControl: Int = this.owedControl,
        minDataFrame: ByteCount = this.minDataFrame,
        smallFrames: H2Rate = this.smallFrames,
    ): H2AbuseLimits =
        H2AbuseLimits(
            resets,
            resetAccounting,
            emptyFrames,
            priorityFrames,
            continuations,
            owedControl,
            minDataFrame,
            smallFrames,
        )

    override fun toString(): String =
        "H2AbuseLimits(resets=$resets, resetAccounting=$resetAccounting, emptyFrames=$emptyFrames, priorityFrames=$priorityFrames, " +
            "continuations=$continuations, owedControl=$owedControl, minDataFrame=$minDataFrame, " +
            "smallFrames=$smallFrames)"

    public companion object {
        /** The table above. */
        public val Default: H2AbuseLimits =
            H2AbuseLimits(
                H2Rate.Bucket(200, 33),
                ResetAccounting.UntilHandlerReturns,
                H2Rate.Bucket(100, 100),
                H2Rate.Bucket(100, 50),
                H2Count.AtMost(16),
                16,
                1024.bytes,
                H2Rate.Bucket(32, 8),
            )
    }
}
