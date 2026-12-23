package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.PeerTransportParams
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.path.activeBasePto
import com.ditchoom.quic.quiche.core.time.WakeSink
import kotlin.time.Duration.Companion.milliseconds

private sealed interface KeepPhase {
    data object Handshaking : KeepPhase

    /** Pinging after [intervalNanos] of silence, worked out when the peer's idle timeout was known and again at each ping: the path's PTO moves. */
    class Established(
        val intervalNanos: Long,
    ) : KeepPhase
}

/**
 * The silence a connection may have before a ping: what the options [asked] for, or half the peer's idle timeout when that is shorter. A
 * connection ends at the smaller of the two ends' idle timeouts (RFC 9000 section 10.1). The options were checked against our own before the
 * connection was made; the peer's is known only from its parameters, and half of it leaves time for a ping that is lost.
 *
 * However short a time the peer names, it counts at least [IDLE_AT_LEAST_PTOS] times the path's PTO ([ptoNanos]): "endpoints MUST increase
 * the idle timeout period to be at least three times the current Probe Timeout" (RFC 9000 section 10.1).
 */
internal fun keepAliveIntervalNanos(
    asked: Long,
    peerIdleMillis: Long,
    ptoNanos: Long,
): Long {
    // Zero: the peer has no idle timeout (RFC 9000 section 18.2).
    if (peerIdleMillis == 0L) return asked
    val counted = maxOf(peerIdleMillis.milliseconds.inWholeNanoseconds, IDLE_AT_LEAST_PTOS * ptoNanos)
    return minOf(asked, counted / 2)
}

/** RFC 9000 section 10.1: how many PTOs an idle timeout is at least. */
internal const val IDLE_AT_LEAST_PTOS = 3

/**
 * Keeps an idle connection alive: once established, after the interval ([keepAliveIntervalNanos]) with nothing received or sent, quiche is
 * asked for an ack-eliciting packet, which the pass's write sends. The wake it offers goes into the connection's one
 * deadline, so no timer is made per ping.
 */
@Confined
internal class KeepAliveTimer(
    private val q: QuicheConnRef,
    private val askedNanos: Long,
) {
    private var phase: KeepPhase = KeepPhase.Handshaking
    private var lastActivity = 0L

    /** Monotonic: the pings asked of quiche. */
    var pinged = 0L
        private set

    /** The connection received or sent something at [now]. */
    fun touched(now: Nanos) {
        lastActivity = now.value
    }

    /** An established connection's turn at [now]: the first starts the idle clock; later ones ping after an idle interval. */
    fun step(now: Nanos) {
        when (val at = phase) {
            is KeepPhase.Handshaking -> {
                phase = established()
                lastActivity = now.value
            }
            is KeepPhase.Established ->
                if (now.value - lastActivity >= at.intervalNanos) {
                    q.api.connSendAckEliciting(q.handle)
                    pinged++
                    lastActivity = now.value
                    phase = established()
                }
        }
    }

    // Reads quiche's parameters and statistics, which allocates: once per ping.
    private fun established() =
        KeepPhase.Established(
            when (val peer = q.api.connPeerTransportParams(q.handle)) {
                is PeerTransportParams.NotYetNegotiated -> askedNanos
                is PeerTransportParams.Negotiated ->
                    keepAliveIntervalNanos(askedNanos, peer.maxIdleTimeoutMillis, q.activeBasePto())
            },
        )

    /** Offers when the next ping is due. */
    fun offerWake(sink: WakeSink) {
        when (val at = phase) {
            is KeepPhase.Handshaking -> Unit
            is KeepPhase.Established -> sink.offer(Nanos(lastActivity + at.intervalNanos))
        }
    }
}

/** Inside, after a write: a write that sent anything is activity. */
internal fun ConnParts.wrote(now: Nanos) =
    when (egress.last()) {
        LastOut.None -> Unit
        LastOut.Kept, LastOut.Dropped -> slots.keepAlive.touched(now)
    }

internal fun KeepAlive.touched(now: Nanos) =
    when (this) {
        is KeepAlive.Off -> Unit
        is KeepAlive.Every -> timer.touched(now)
    }

internal fun KeepAlive.step(now: Nanos) =
    when (this) {
        is KeepAlive.Off -> Unit
        is KeepAlive.Every -> timer.step(now)
    }

internal fun KeepAlive.offerWake(sink: WakeSink) =
    when (this) {
        is KeepAlive.Off -> Unit
        is KeepAlive.Every -> timer.offerWake(sink)
    }

/** Monotonic: the keep-alive pings asked of quiche. */
internal fun KeepAlive.pinged(): Long =
    when (this) {
        is KeepAlive.Off -> 0L
        is KeepAlive.Every -> timer.pinged
    }
