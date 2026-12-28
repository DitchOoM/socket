@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: what the system said is judged here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.time.WakeSink

/**
 * What the connection knows of its network. Every report is a hint and ends nothing: a flap is ridden out, a usable
 * network nudges the connection to send at once, a network without the socket's address or a pinned network gone has the
 * connection probe the socket it has. Only the socket's own final error, the connection's close, the peer or the idle
 * timeout end it. An idle timeout that passes while the last report was bad ends as the reason it says: [ConnEnd.NetworkLost]
 * for no usable network or a pinned one gone, [ConnEnd.LocalAddressGone] for a network without the socket's address. A
 * datagram from the peer, or a socket moved to a new local address, shows the network is there: the state goes back.
 */
@Confined
internal class NetworkWatch(
    started: Nanos,
    /** The idle timeout this side asked for. */
    val idle: IdleTimeout,
) {
    private var probes: ReportProbes = ReportProbes.AtOnce

    private var known = NetworkKnown.Usable
    private var heardAt = started.value

    /** The system said [change]: what is known after it, and what to do now ([NetworkChange]'s table). */
    fun changed(change: NetworkChange): NetworkStep {
        when (val after = change.known) {
            is AfterReport.AsBefore -> Unit
            is AfterReport.Is -> known = after.now
        }
        return change.step
    }

    /** Whether the last report called the network down and no datagram has come since. */
    fun carrying(): Carrying = known.carrying

    /** The socket moved to a new local address: there is a usable network. */
    fun moved() {
        known = NetworkKnown.Usable
    }

    /** A datagram arrived from the peer at [now]: whatever was reported, the network carries. */
    fun heard(now: Nanos) {
        known = NetworkKnown.Usable
        heardAt = now.value
    }

    /** How long before [now] the peer's last datagram came, or the connection began. */
    fun quietNanos(now: Nanos): Long = now.value - heardAt

    /** The system said something at [now]: whether the carrying path is probed for it at once ([ReportProbes]). */
    fun reported(now: Nanos): Probes =
        when (val was = probes) {
            is ReportProbes.AtOnce -> leave(now)
            is ReportProbes.Free -> if (now < was.from) Probes.Wait.also { probes = ReportProbes.Owed(was.from) } else leave(now)
            is ReportProbes.Owed -> probesDue(now)
        }

    /** Each serve at [now]: what is owed leaves once it is due. */
    fun probesDue(now: Nanos): Probes =
        when (val was = probes) {
            is ReportProbes.AtOnce, is ReportProbes.Free -> Probes.Wait
            is ReportProbes.Owed -> if (now < was.due) Probes.Wait else leave(now)
        }

    fun offerWake(sink: WakeSink) =
        when (val was = probes) {
            is ReportProbes.AtOnce, is ReportProbes.Free -> Unit
            is ReportProbes.Owed -> sink.offer(was.due)
        }

    private fun leave(now: Nanos): Probes {
        probes = ReportProbes.Free(now + ASK_AGAIN_NANOS)
        return Probes.Leave
    }

    /** The end quiche reported, named for the last report when it is an idle timeout after a bad one. */
    fun endOf(quiche: ConnEnd): ConnEnd {
        if (quiche !is ConnEnd.IdleTimeout) return quiche
        return when (known.idleEnd) {
            IdleEnd.IdleTimeout -> quiche
            IdleEnd.NetworkLost -> ConnEnd.NetworkLost
            IdleEnd.AddressGone -> ConnEnd.LocalAddressGone
        }
    }
}
