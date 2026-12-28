package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.NetworkChangeKind
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.path.ASK_AGAIN_NANOS
import com.ditchoom.quic.quiche.core.path.Carrying
import com.ditchoom.quic.quiche.core.time.WakeSink

/**
 * What the operating system said about the network, as a connection is told it. Each is a hint: it may make the
 * connection probe or judge its path sooner, and never ends it. The report is already old when it is acted on, and data
 * may still flow.
 */
internal enum class NetworkChange {
    /** A usable network appeared where there was none. */
    Usable,

    /** The usable network changed to another one under the carrying socket's address: a socket on a port of its own is asked on it. */
    Rehomed,

    /** No usable network at all. */
    Gone,

    /** A usable network without the local address the connection's socket is bound to, which it does not follow. */
    Moved,

    /** The network the connection's socket is pinned to is reported gone: the pinned socket stays, and nothing moves it. */
    PinnedLost,

    /** The platform said something of its network, which is usable as before, while the path was silent: the path may carry again. */
    News,
    ;

    /** What an observer is told of it. */
    val kind: NetworkChangeKind
        get() =
            when (this) {
                Usable -> NetworkChangeKind.Usable
                Rehomed -> NetworkChangeKind.Rehomed
                Gone -> NetworkChangeKind.Gone
                Moved -> NetworkChangeKind.Moved
                PinnedLost -> NetworkChangeKind.PinnedLost
                News -> NetworkChangeKind.News
            }
}

/** What a connection does about a change. None of it ends the connection. */
internal enum class NetworkStep {
    /** Have quiche send its probes at once: what the outage lost is resent now and answered in one round trip. */
    Nudge,

    /**
     * Probe the socket it has, and the path a move is testing, at once: a peer that answers shows the report was stale, and a socket that cannot send fails
     * on its own, and is replaced or ends the connection ([OnSocketLoss][com.ditchoom.quic.quiche.core.udp.OnSocketLoss]). Nothing moves and no other network is used.
     */
    Probe,

    /** Keep the connection: the idle timeout still bounds an outage, and a usable network nudges it. */
    Wait,
}

/** What the connection last heard about its network, and what an idle timeout then says. */
private enum class Watch {
    /** A usable network, or a datagram arrived since the last report: an idle timeout is an idle timeout. */
    Usable,

    /** No usable network was reported: an idle timeout ends as [ConnEnd.NetworkLost]. */
    NoNetwork,

    /** A usable network without the socket's address was reported: an idle timeout ends as [ConnEnd.LocalAddressGone]. */
    AddressAbsent,

    /** The network the socket is pinned to was reported gone: an idle timeout ends as [ConnEnd.NetworkLost]. */
    PinnedGone,
}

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

    private var watch = Watch.Usable
    private var heardAt = started.value

    fun changed(change: NetworkChange): NetworkStep =
        when (change) {
            NetworkChange.Usable, NetworkChange.Rehomed -> {
                watch = Watch.Usable
                NetworkStep.Nudge
            }
            NetworkChange.Gone -> {
                watch = Watch.NoNetwork
                NetworkStep.Wait
            }
            NetworkChange.Moved -> {
                watch = Watch.AddressAbsent
                NetworkStep.Probe
            }
            NetworkChange.PinnedLost -> {
                watch = Watch.PinnedGone
                NetworkStep.Probe
            }
            // Says nothing of the network the last report did not.
            NetworkChange.News -> NetworkStep.Probe
        }

    /** Whether the last report called the network down and no datagram has come since. */
    fun carrying(): Carrying =
        when (watch) {
            Watch.Usable -> Carrying.Alive
            Watch.NoNetwork, Watch.AddressAbsent, Watch.PinnedGone -> Carrying.Dark
        }

    /** The socket moved to a new local address: there is a usable network. */
    fun moved() {
        watch = Watch.Usable
    }

    /** A datagram arrived from the peer at [now]: whatever was reported, the network carries. */
    fun heard(now: Nanos) {
        watch = Watch.Usable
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
        return when (watch) {
            Watch.Usable -> quiche
            Watch.NoNetwork, Watch.PinnedGone -> ConnEnd.NetworkLost
            Watch.AddressAbsent -> ConnEnd.LocalAddressGone
        }
    }
}
