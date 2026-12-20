@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.quic

import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.Value
import com.ditchoom.outcome.WireCode
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Violation
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.put
import com.ditchoom.transport.InternalSocketApi

/**
 * What a QUIC peer did, as far as this stack can tell: the engine (quiche) judges every wire rule and closes the
 * connection itself, so a violation here is reported, coarsely typed, and never relaxable: no leaf implements
 * `Tolerable`, so no policy can tolerate one.
 */
sealed interface QuicViolation : Violation {
    override val at: FrameKind get() = FrameKind.None
    override val evidence: Evidence get() = Evidence.None

    /** quiche closed the connection over the peer with [transportErrorCode] (RFC 9000 section 20.1), which this layer did not judge. */
    @Value
    class EngineClosed(
        val transportErrorCode: Long,
    ) : QuicViolation {
        override val code: WireCode get() = QuicErrorCode(QuicError.fromTransportCode(transportErrorCode))
        override val spec: SpecRef get() = SpecRef("RFC 9000 section 20.1")
        override val path: String get() = "Quic/Engine/EngineClosed"

        override fun toString(): String = "Quic/Engine/EngineClosed(0x${transportErrorCode.toString(16)})"
    }
}

/** The engine closed the connection over the peer: [violation], told to an observer once. Level [Level.Problem]: a peer broke its protocol. */
@ConsistentCopyVisibility
data class QuicPeerViolated
    @InternalQuicApi
    constructor(
        val violation: QuicViolation,
        override val at: Where,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Problem

        override fun write(out: FactWriter) = out.put("violation", violation)
    }
