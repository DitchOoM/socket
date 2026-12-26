package com.ditchoom.quic.quiche.core.life

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.quiche.PeerTransportParams
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

/** A gap between two datagrams that no exchange under way leaves: only after one is quiche asked whether the datagram closed it. */
internal const val LONG_QUIET_NANOS = 1_000_000_000L

internal fun IdleTimeout.passedIn(quietNanos: Long): Boolean =
    when (this) {
        is IdleTimeout.After -> quietNanos.nanoseconds >= duration
        is IdleTimeout.Never -> false
    }

/** RFC 9000 section 18.2: a peer that said 0, or nothing yet, has none. */
internal fun QuicheConnRef.peersIdleTimeout(): IdleTimeout =
    when (val said = api.connPeerTransportParams(handle)) {
        is PeerTransportParams.NotYetNegotiated -> IdleTimeout.Never
        is PeerTransportParams.Negotiated ->
            when (val made = IdleTimeout.After.of(said.maxIdleTimeoutMillis.milliseconds)) {
                is IdleTimeout.After.Made.Ok -> made.timeout
                is IdleTimeout.After.Made.NotPositive -> IdleTimeout.Never
            }
    }
