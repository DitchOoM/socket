@file:OptIn(com.ditchoom.sansio.InternalSansIoApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.outcome.Limit
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.LimitOutOfRange
import com.ditchoom.sansio.Unread
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The settings of one HTTP/2 client connection: what it advertises in its SETTINGS (RFC 9113 §6.5.2) and the bounds it
 * keeps. Built from [Default] with one `with…` per field, each returning a new value.
 */
@ExperimentalHttpApi
public class H2Settings private constructor(
    /**
     * The streams this side runs at once, whatever the server allows: the size of its stream table. Times [streamWindow] it is what a client
     * connection holds when none of its answers is read.
     */
    public val maxConcurrentStreams: Int,
    /**
     * SETTINGS_INITIAL_WINDOW_SIZE: the bytes of content the peer may send on one stream before credit, and so what this side holds of one
     * that is not read. A client connection holds as much for each of its streams at worst: [maxConcurrentStreams] times this, 100 MiB with
     * [Default] and 800 MiB with a window of 8 MiB. Raise one and lower the other to keep the product.
     */
    public val streamWindow: ByteCount,
    /**
     * The bytes of content the peer may send on the connection before credit (raised by WINDOW_UPDATE). A client gives the credit back as
     * content arrives, so this bounds what is under way and not what its callers hold ([mostHeld]); a server as its handlers read.
     */
    public val connectionWindow: ByteCount,
    /** SETTINGS_MAX_FRAME_SIZE: the largest frame payload this side reads. */
    public val maxFrameSize: ByteCount,
    /** SETTINGS_HEADER_TABLE_SIZE: the HPACK dynamic table this side keeps for the server's field sections. */
    public val headerTableSize: ByteCount,
    /**
     * SETTINGS_MAX_HEADER_LIST_SIZE, and the bound on one header block's encoded size: [HeadLimits.maxHeadBytes]; the
     * fields in one section: [HeadLimits.maxFields].
     */
    public val headLimits: HeadLimits,
    /** How long the server's SETTINGS, and its ACK of ours, may take before the connection fails (§6.5.3). */
    public val settingsWait: Duration,
    /** How long a probe's PING may wait for its ACK. */
    public val pingWait: Duration,
    /** How long after this side's GOAWAY with an error the link may stay before it is aborted. */
    public val closeWait: Duration,
) {
    /**
     * What the callers of one client connection hold of answers they do not read, at most: [streamWindow] for each of
     * [maxConcurrentStreams], and less than one more of answers that are over. 101 MiB with [Default].
     */
    @InternalHttpApi
    public val mostHeld: ByteCount get() = ((maxConcurrentStreams + 1L) * streamWindow.inWholeBytes).bytes

    /** [mostHeld], of [maxConcurrentStreams] streams: what a client connection's transport must be able to hold. */
    @InternalHttpApi
    public val unreadOfClient: Unread get() = Unread.AtMost(mostHeld, maxConcurrentStreams)

    /** @throws LimitOutOfRange when [streams] is less than one. */
    public fun withMaxConcurrentStreams(streams: Int): H2Settings {
        if (streams < 1) throw LimitOutOfRange(H2Limit.ConcurrentStreams, streams.toLong())
        return H2Settings(
            streams,
            streamWindow,
            connectionWindow,
            maxFrameSize,
            headerTableSize,
            headLimits,
            settingsWait,
            pingWait,
            closeWait,
        )
    }

    /**
     * These settings with [bytes] for each stream. Memory follows it: a client connection may hold [maxConcurrentStreams] times [bytes] of
     * answers that are not read ([streamWindow]).
     *
     * @throws LimitOutOfRange when [bytes] is less than one (2^31−1 is the most an Int holds, and the RFC's bound).
     */
    public fun withStreamWindow(bytes: ByteCount): H2Settings {
        if (bytes < 1.bytes) throw LimitOutOfRange(H2Limit.StreamWindow, bytes.inWholeBytes)
        return H2Settings(
            maxConcurrentStreams,
            bytes,
            connectionWindow,
            maxFrameSize,
            headerTableSize,
            headLimits,
            settingsWait,
            pingWait,
            closeWait,
        )
    }

    /** @throws LimitOutOfRange when [bytes] is less than 65535, the window every connection starts with. */
    public fun withConnectionWindow(bytes: ByteCount): H2Settings {
        if (bytes < DEFAULT_WINDOW.bytes) throw LimitOutOfRange(H2Limit.ConnectionWindow, bytes.inWholeBytes)
        return H2Settings(
            maxConcurrentStreams,
            streamWindow,
            bytes,
            maxFrameSize,
            headerTableSize,
            headLimits,
            settingsWait,
            pingWait,
            closeWait,
        )
    }

    /** @throws LimitOutOfRange when [bytes] is outside 2^14..2^24−1 (§6.5.2). */
    public fun withMaxFrameSize(bytes: ByteCount): H2Settings {
        if (bytes < MIN_FRAME.bytes || bytes > MAX_FRAME.bytes) throw LimitOutOfRange(H2Limit.FrameSize, bytes.inWholeBytes)
        return H2Settings(
            maxConcurrentStreams,
            streamWindow,
            connectionWindow,
            bytes,
            headerTableSize,
            headLimits,
            settingsWait,
            pingWait,
            closeWait,
        )
    }

    /** @throws LimitOutOfRange when [bytes] is negative. */
    public fun withHeaderTableSize(bytes: ByteCount): H2Settings {
        if (bytes < ByteCount.ZERO) throw LimitOutOfRange(H2Limit.HeaderTable, bytes.inWholeBytes)
        return H2Settings(
            maxConcurrentStreams,
            streamWindow,
            connectionWindow,
            maxFrameSize,
            bytes,
            headLimits,
            settingsWait,
            pingWait,
            closeWait,
        )
    }

    public fun withHeadLimits(limits: HeadLimits): H2Settings =
        H2Settings(
            maxConcurrentStreams,
            streamWindow,
            connectionWindow,
            maxFrameSize,
            headerTableSize,
            limits,
            settingsWait,
            pingWait,
            closeWait,
        )

    /** @throws WaitNotPositive when [wait] is not above zero. */
    public fun withSettingsWait(wait: Duration): H2Settings {
        if (!wait.isPositive()) throw WaitNotPositive(wait)
        return H2Settings(
            maxConcurrentStreams,
            streamWindow,
            connectionWindow,
            maxFrameSize,
            headerTableSize,
            headLimits,
            wait,
            pingWait,
            closeWait,
        )
    }

    /** @throws WaitNotPositive when [wait] is not above zero. */
    public fun withPingWait(wait: Duration): H2Settings {
        if (!wait.isPositive()) throw WaitNotPositive(wait)
        return H2Settings(
            maxConcurrentStreams,
            streamWindow,
            connectionWindow,
            maxFrameSize,
            headerTableSize,
            headLimits,
            settingsWait,
            wait,
            closeWait,
        )
    }

    /** @throws WaitNotPositive when [wait] is not above zero. */
    public fun withCloseWait(wait: Duration): H2Settings {
        if (!wait.isPositive()) throw WaitNotPositive(wait)
        return H2Settings(
            maxConcurrentStreams,
            streamWindow,
            connectionWindow,
            maxFrameSize,
            headerTableSize,
            headLimits,
            settingsWait,
            pingWait,
            wait,
        )
    }

    override fun toString(): String =
        "H2Settings(streams=$maxConcurrentStreams, streamWindow=$streamWindow, connectionWindow=$connectionWindow, " +
            "maxFrameSize=$maxFrameSize, headerTableSize=$headerTableSize, $headLimits, settingsWait=$settingsWait, " +
            "pingWait=$pingWait, closeWait=$closeWait)"

    public companion object {
        internal const val DEFAULT_WINDOW = 65_535
        internal const val MIN_FRAME = 1 shl 14
        internal const val MAX_FRAME = (1 shl 24) - 1

        /**
         * 100 streams, 1 MiB per stream and 16 MiB per connection (what Chrome and Go grant), 16 KiB frames, a 4 KiB
         * HPACK table, [HeadLimits.Default], ten seconds for SETTINGS and PING, one second to close.
         */
        public val Default: H2Settings =
            H2Settings(100, 1.MiB, 16.MiB, MIN_FRAME.bytes, 4.KiB, HeadLimits.Default, 10.seconds, 10.seconds, 1.seconds)
    }
}

/** The HTTP/2 [Limit] ids, in the protocol half (`0x4832_xxxx`, "H2"). */
@ExperimentalHttpApi
public object H2Limit {
    /** [H2Settings.maxConcurrentStreams]. */
    public val ConcurrentStreams: Limit = Limit(0x4832_0001)

    /** [H2Settings.streamWindow]. */
    public val StreamWindow: Limit = Limit(0x4832_0002)

    /** [H2Settings.connectionWindow]. */
    public val ConnectionWindow: Limit = Limit(0x4832_0003)

    /** [H2Settings.maxFrameSize]. */
    public val FrameSize: Limit = Limit(0x4832_0004)

    /** [H2Settings.headerTableSize]. */
    public val HeaderTable: Limit = Limit(0x4832_0005)

    /** The events of an [H2Rate.Bucket] at once. */
    public val RateBurst: Limit = Limit(0x4832_0006)

    /** The events an [H2Rate.Bucket] refills each second. */
    public val RateRefill: Limit = Limit(0x4832_0007)

    /** [H2AbuseLimits.continuations]. */
    public val Continuations: Limit = Limit(0x4832_0008)

    /** [H2AbuseLimits.owedControl]. */
    public val OwedControl: Limit = Limit(0x4832_0009)

    /** [H2AbuseLimits.minDataFrame]. */
    public val MinDataFrame: Limit = Limit(0x4832_000A)
}

/** A wait of [H2Settings] was given [wait], which is not above zero. */
@ExperimentalHttpApi
public class WaitNotPositive(
    public val wait: Duration,
) : IllegalArgumentException() {
    override fun toString(): String = "WaitNotPositive($wait)"
}

/** One stream of an HTTP/2 connection, by its id (odd: this side opened it). */
@ExperimentalHttpApi
@JvmInline
public value class H2Stream(
    public val id: Int,
) {
    override fun toString(): String = "H2Stream($id)"
}

/** Whether an HTTP/2 client connection opened a stream for a request. */
@ExperimentalHttpApi
@JvmInline
public value class H2Open private constructor(
    public val raw: Int,
) {
    /** Branches on the answer. A thin shim: the encoding is read by non-inline members. */
    public inline fun <R> fold(
        opened: (stream: H2Stream) -> R,
        busy: () -> R,
        closed: () -> R,
    ): R =
        when {
            raw > 0 -> opened(H2Stream(raw))
            raw == BUSY -> busy()
            else -> closed()
        }

    override fun toString(): String = fold({ "H2Open.Opened(${it.id})" }, { "H2Open.Busy" }, { "H2Open.Closed" })

    public companion object {
        @PublishedApi internal const val BUSY: Int = 0
        private const val CLOSED = -1

        /**
         * Every stream this connection may run at once is running (the server's SETTINGS_MAX_CONCURRENT_STREAMS, or
         * [H2Settings.maxConcurrentStreams]): try again once one ends, or use another connection.
         */
        public val Busy: H2Open = H2Open(BUSY)

        /** The connection opens no more streams: it is closing, received GOAWAY, failed, ended, or ran out of ids. */
        public val Closed: H2Open = H2Open(CLOSED)

        internal fun opened(id: Int): H2Open = H2Open(id)
    }
}

/**
 * [H2Client.send] was given a request with [name], a field HTTP/2 does not carry: Connection, Keep-Alive,
 * Proxy-Connection, Transfer-Encoding, Upgrade, or `TE` other than `trailers` (RFC 9113 §8.2.2).
 */
@ExperimentalHttpApi
public class ConnectionSpecificField(
    public val name: FieldName,
) : IllegalArgumentException() {
    override fun toString(): String = "ConnectionSpecificField(${name.text})"
}

/** [H2Client.send] was given CONNECT: the plain method (RFC 9113 §8.5) is not tunnelled here; the extended one (RFC 8441) is [H2Client.tunnel]. */
@ExperimentalHttpApi
public class ConnectNotSupported : IllegalArgumentException() {
    override fun toString(): String = "ConnectNotSupported"
}
