package com.ditchoom.quic

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.network.NetworkId
import com.ditchoom.outcome.Value
import kotlin.time.Duration

/**
 * One path of a connection: from an address of this side to one of the peer's. A connection has one, two while it moves to another network, and
 * two for as long as it runs where both ends keep a spare one ([QuicMultipath]).
 */
class QuicPath
    @InternalQuicApi
    constructor(
        /** Where it runs. */
        val ends: QuicPathEnds,
        /** What the connection does with it. */
        val use: QuicPathUse,
        val roundTrip: QuicRoundTrip,
        val congestionWindowBytes: ByteCount,
        val pathMtuBytes: ByteCount,
        val deliveryRateBytesPerSecond: Long,
        /** Probe timeouts that fired on this path. */
        val probeTimeouts: Long,
        val packetsSent: Long,
        val packetsReceived: Long,
        val packetsLost: Long,
    ) {
        override fun toString(): String = "QuicPath($ends, $use, $roundTrip)"
    }

/**
 * Where a path runs: from [local] to [remote], over [network]. A server is not told which of its networks a client came by, so there, and where the platform names
 * none, [network] is [NetworkId.Unidentified].
 */
@Value
class QuicPathEnds
    @InternalQuicApi
    constructor(
        val local: SocketAddress,
        val remote: SocketAddress,
        val network: NetworkId,
    )

/** What a connection does with one of its paths. */
sealed interface QuicPathUse {
    /** What the connection sends goes over it. */
    data object Carries : QuicPathUse

    /** The peer answered on it, and nothing is sent there now: it can carry at once. */
    data object Ready : QuicPathUse

    /** It was asked and has not answered: the connection waits to learn whether it works. */
    data object Waits : QuicPathUse

    /** The connection has gone from it to another one. What the peer still sends there is read, and nothing is sent. */
    data object Left : QuicPathUse
}

/** The round trip of a path (RFC 9002 section 5). */
sealed interface QuicRoundTrip {
    /** What the connection reckons with now: measured, or assumed until the first answer. */
    val expected: Duration

    /** Nothing was measured on the path yet: its timers run on [expected] (RFC 9002 section 6.2.2). */
    @Value
    class Assumed(
        override val expected: Duration,
    ) : QuicRoundTrip

    @Value
    class Measured(
        val smoothed: Duration,
        val shortest: Duration,
        val longest: Duration,
        val variance: Duration,
    ) : QuicRoundTrip {
        override val expected: Duration get() = smoothed
    }
}
