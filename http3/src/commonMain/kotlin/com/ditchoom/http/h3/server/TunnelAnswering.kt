@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.server

import com.ditchoom.http.HttpWatch
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.ResetWhy
import com.ditchoom.http.h3.SectionToSend
import com.ditchoom.http.h3.resetQuietly
import com.ditchoom.http.h3.tunnel.CAPSULE_PROTOCOL
import com.ditchoom.http.h3.tunnel.CAPSULE_PROTOCOL_ON
import com.ditchoom.http.h3.tunnel.TunnelCore
import com.ditchoom.http.h3.tunnel.TunnelOver
import com.ditchoom.http.h3.tunnel.UdpTunnelAnswer
import com.ditchoom.http.h3.tunnel.UdpTunnelHolder
import com.ditchoom.http.h3.tunnel.UdpTunnelLimits
import com.ditchoom.http.h3.tunnel.UdpTunnelRefusal
import com.ditchoom.http.h3.tunnel.UdpTunnelRefusedByUs
import com.ditchoom.http.h3.tunnel.tellTunnel
import com.ditchoom.outcome.Failure
import com.ditchoom.quic.SendEnd
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Where
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.udp.UdpConnectError
import com.ditchoom.udp.UdpNotConnected
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

// What a proxy's tunnels and relays have in common: the answer to the request, and the end of one nobody uses.

/** Answers one request, once, and tells the observer first. */
internal class TunnelAnswering(
    private val stream: H3Stream,
    private val encode: suspend (List<QpackHeaderField>) -> SectionToSend,
    private val watch: HttpWatch,
    private val limits: UdpTunnelLimits,
) {
    /** Grants the tunnel, with [more] in the answer. Answers false when the client is gone. */
    suspend fun granted(vararg more: QpackHeaderField): Boolean =
        written(listOf(QpackHeaderField(":status", "200"), QpackHeaderField(CAPSULE_PROTOCOL, CAPSULE_PROTOCOL_ON), *more), SendEnd.More)

    /** Answers [status], with [error] of RFC 9209 as its Proxy-Status when one names what happened. */
    suspend fun status(
        why: UdpTunnelRefusal,
        status: Int,
        error: ProxyError = ProxyError.None,
    ) {
        tell(why, UdpTunnelAnswer.Status(status))
        val fields = ArrayList<QpackHeaderField>(2)
        fields += QpackHeaderField(":status", status.toString())
        if (error != ProxyError.None) fields += QpackHeaderField("proxy-status", "$PROXY_NAME; error=${error.token}")
        written(fields, SendEnd.Finish).let { }
    }

    /** Every place of [whose] is taken. */
    suspend fun full(whose: UdpTunnelHolder) {
        val share =
            when (whose) {
                UdpTunnelHolder.Connection -> limits.connection
                UdpTunnelHolder.Client -> limits.client
                UdpTunnelHolder.Proxy -> limits.proxy
            }
        status(UdpTunnelRefusal.TooMany(whose, share.tunnels), 503, ProxyError.TooMany)
    }

    suspend fun reset(
        why: UdpTunnelRefusal,
        code: Long,
        reason: ResetWhy,
    ) {
        tell(why, UdpTunnelAnswer.Reset(code))
        stream.resetQuietly(code, reason)
    }

    /** The target's socket was not made, for [failure]: what went wrong, and nothing of this machine or what the name resolved to. */
    suspend fun notOpened(failure: Failure) {
        when (failure) {
            is Unreachable ->
                when (failure.why) {
                    is TransportFailure.Connect.NotAllowed -> status(UdpTunnelRefusal.AddressNotAllowed, 403, ProxyError.Prohibited)
                    is TransportFailure.UnknownHost -> status(UdpTunnelRefusal.NameNotFound, 502, ProxyError.NoName)
                    is TransportFailure.Timeout -> status(UdpTunnelRefusal.NameTooSlow, 504, ProxyError.NameTooSlow)
                    else -> status(UdpTunnelRefusal.NoRoute, 502, ProxyError.Unroutable)
                }
            is UdpNotConnected ->
                when (failure.error) {
                    is UdpConnectError.Unreachable -> status(UdpTunnelRefusal.NoRoute, 502, ProxyError.Unroutable)
                    else -> status(UdpTunnelRefusal.NoSocket, 503, ProxyError.Internal)
                }
            else -> status(UdpTunnelRefusal.NoSocket, 503, ProxyError.Internal)
        }
    }

    private fun tell(
        why: UdpTunnelRefusal,
        answer: UdpTunnelAnswer,
    ) = watch.tellTunnel { UdpTunnelRefusedByUs(Where.Stream(it, stream.streamId.id), why, answer) }

    private suspend fun written(
        fields: List<QpackHeaderField>,
        end: SendEnd,
    ): Boolean =
        try {
            encode(fields).sendOn(stream, end)
            true
        } catch (_: Http3TransportException) {
            // The client reset the request or the connection ended: nobody is left to tell.
            false
        }

    private companion object {
        /** What a Proxy-Status names this proxy by (RFC 9209 section 2): no name of the host. */
        const val PROXY_NAME = "udp-proxy"
    }
}

/** The errors of RFC 9209 section 2.3 a refused tunnel's Proxy-Status names. */
internal enum class ProxyError(
    val token: String,
) {
    /** The status says it all. */
    None(""),
    TooMany("connection_limit_reached"),
    Prohibited("destination_ip_prohibited"),
    NoName("dns_error"),
    NameTooSlow("dns_timeout"),
    Unroutable("destination_ip_unroutable"),
    Internal("proxy_internal_error"),
}

/** When a tunnel's last datagram passed, either way. */
internal class TunnelActivity(
    private val clock: Clock,
) {
    private val at = AtomicLong(clock.now().raw)

    fun seen() = at.store(clock.now().raw)

    private fun last(): Long = at.load()

    /** Ends [core] once nothing passed for [idle]. */
    suspend fun endWhenIdle(
        core: TunnelCore,
        idle: Duration,
    ) {
        if (idle.isInfinite()) return
        while (true) {
            val due = last() + idle.inWholeNanoseconds
            if (clock.now().raw >= due) return core.settle(TunnelOver.Idle)
            clock.sleepUntil(Nanos(due))
        }
    }
}
