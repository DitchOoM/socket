@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.Dial
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Status
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.DialCheck
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** Whether an HTTP/3 server is a UDP proxy (RFC 9298), and for whom. */
@ExperimentalHttpApi
public sealed interface UdpProxyUse {
    /** It is none, and says so: nothing of a tunnel is offered, and a request for one is answered 501. The default. */
    public data object Off : UdpProxyUse

    /**
     * It is one: a client that [admission] lets in gets UDP packets sent to its target, from this server's address.
     *
     * A proxy that sends anywhere for anybody is an open one: others attack with it, and reach through it what only this machine can. So
     * every tunnel is asked about, [targets] are public addresses alone unless the app says otherwise, and [limits] bound what a
     * connection, a client and all of them together may do. The proxy is this object: servers and connections given the same one share
     * its limits, and each `with…` makes another proxy with counts of its own.
     *
     * ```
     * val proxy = UdpProxyUse.On { ask ->
     *     if (ask.fields.hasGoodToken()) UdpTunnelAdmit.Allow else UdpTunnelAdmit.Refuse(Status(403))
     * }
     * Http3ServerOptions.Default.withUdpProxy(proxy)
     * ```
     */
    @Value
    public class On private constructor(
        public val admission: UdpTunnelAdmission,
        /** Which addresses a tunnel may lead to, beside what [admission] says of its name. */
        public val targets: UdpTunnelTargets,
        /** The path tunnels are asked for at: [UdpProxyPath.WellKnown] by default. */
        public val path: UdpProxyPath,
        public val limits: UdpTunnelLimits,
        /** Whether clients also get an address here, where others reach them: [UdpRelayUse.Off] by default. */
        public val relay: UdpRelayUse,
    ) : UdpProxyUse {
        public constructor(admission: UdpTunnelAdmission) :
            this(admission, UdpTunnelTargets.PublicOnly, UdpProxyPath.WellKnown, UdpTunnelLimits.Default, UdpRelayUse.Off)

        /** The tunnels of every connection that has this. */
        internal val ledger = TunnelLedger(limits)

        public fun withTargets(targets: UdpTunnelTargets): On = On(admission, targets, path, limits, relay)

        public fun withPath(path: UdpProxyPath): On = On(admission, targets, path, limits, relay)

        public fun withLimits(limits: UdpTunnelLimits): On = On(admission, targets, path, limits, relay)

        public fun withRelay(relay: UdpRelayUse): On = On(admission, targets, path, limits, relay)

        override fun toString(): String = "UdpProxyUse.On($targets, $path, $limits, $relay)"
    }
}

/** Decides about each tunnel a client asks for, before its target is resolved. It may suspend; what it throws is answered 500. */
@ExperimentalHttpApi
public fun interface UdpTunnelAdmission {
    public suspend fun admit(ask: UdpTunnelAsk): UdpTunnelAdmit
}

/** One tunnel a client asks this server for. */
@ExperimentalHttpApi
public class UdpTunnelAsk internal constructor(
    /** The target as the client named it. What a name resolves to is judged by [UdpProxyUse.On.targets], not here. */
    public val target: Dial.HostPort,
    /** The proxy as the client named it. */
    public val authority: Authority,
    /** The request's fields: who asks, if the proxy wants to know. */
    public val fields: Fields,
    /** Where the client's packets come from. */
    public val client: SocketAddress,
) {
    override fun toString(): String = "UdpTunnelAsk($target from $client)"
}

/** What a [UdpTunnelAdmission] answers. */
@ExperimentalHttpApi
public sealed interface UdpTunnelAdmit {
    /** The tunnel is opened, when its target may be reached. */
    public data object Allow : UdpTunnelAdmit

    /** The tunnel is refused with [status], a 4xx or 5xx; any other is answered as 403. */
    @Value
    public class Refuse(
        public val status: Status,
    ) : UdpTunnelAdmit
}

/**
 * Which addresses a proxy's tunnels may lead to. A name is resolved once, and the very address that is then sent to is what is judged, so a
 * name that resolves to something else a moment later changes nothing.
 */
@ExperimentalHttpApi
public sealed interface UdpTunnelTargets {
    /**
     * Addresses of the public internet alone, and none of this proxy's own: [DialCheck.PublicAddressesOnly] refuses this host, private
     * networks, link-local addresses, multicast and what clouds answer inside, and a target that is the address the proxy would send from
     * is refused too, or one whose own address the system does not say. A proxy behind a NAT does not know the public address it has there,
     * nor which other public addresses trust it: refuse those in the config's `withDialCheck`, which is asked as well.
     */
    public data object PublicOnly : UdpTunnelTargets

    /** The addresses [check] allows, whatever they are: for a proxy into a network of its own. */
    @Value
    public class Checked(
        public val check: DialCheck,
    ) : UdpTunnelTargets
}

/** Whose tunnels a limit counts. */
@ExperimentalHttpApi
public enum class UdpTunnelHolder {
    /** One connection's. */
    Connection,

    /** Those of every connection from one IPv4 address, or from one /64 of IPv6. */
    Client,

    /** All of the proxy's. */
    Proxy,
}

/**
 * What one [UdpTunnelHolder] may have: [tunnels] open or being opened at once, and [rate] for their datagrams together, both ways.
 *
 * @throws UdpTunnelLimitOutOfRange when [tunnels] is below 1.
 */
@ExperimentalHttpApi
@Value
public class UdpTunnelShare(
    public val tunnels: Int,
    public val rate: UdpTunnelRate,
) {
    init {
        if (tunnels < 1) throw UdpTunnelLimitOutOfRange(tunnels.toString())
    }
}

/**
 * What tunnels may use. A tunnel counts against its connection, its client and the proxy, and is refused with 503 when one of them is full.
 * A client's and the proxy's places stay taken for at least a second: nobody opens more tunnels in a second than may be open at once.
 */
@ExperimentalHttpApi
@Value
public class UdpTunnelLimits private constructor(
    /** One connection's share. */
    public val connection: UdpTunnelShare,
    /** The share of all connections of one client: one IPv4 address, or one /64 of IPv6. Many people may be behind one address of a carrier. */
    public val client: UdpTunnelShare,
    /**
     * The share of all clients together. Each tunnel is a socket, so its tunnels stay under what the system lets a process open. What others
     * send to a client's relay is no part of its rate: [UdpRelayLimits.rate].
     */
    public val proxy: UdpTunnelShare,
    /** How long a tunnel with no datagram either way stays open. RFC 9298 section 3.1 wants no less than two minutes. */
    public val idle: Duration,
) {
    public fun withConnection(share: UdpTunnelShare): UdpTunnelLimits = UdpTunnelLimits(share, client, proxy, idle)

    public fun withClient(share: UdpTunnelShare): UdpTunnelLimits = UdpTunnelLimits(connection, share, proxy, idle)

    public fun withProxy(share: UdpTunnelShare): UdpTunnelLimits = UdpTunnelLimits(connection, client, share, idle)

    /** [Duration.INFINITE] never ends an idle tunnel. @throws UdpTunnelLimitOutOfRange when [idle] is not above zero. */
    public fun withIdle(idle: Duration): UdpTunnelLimits {
        if (!idle.isPositive()) throw UdpTunnelLimitOutOfRange(idle.toString())
        return UdpTunnelLimits(connection, client, proxy, idle)
    }

    public companion object {
        /**
         * A connection: 16 tunnels, 10,000 datagrams and 100 Mbit a second. A client: 64 tunnels, 20,000 datagrams and 200 Mbit a second.
         * The proxy: 512 tunnels, 100,000 datagrams and 1 Gbit a second. Two minutes idle.
         */
        public val Default: UdpTunnelLimits =
            UdpTunnelLimits(
                UdpTunnelShare(16, UdpTunnelRate.PerSecond.of(10_000, 12_500_000.bytes)),
                UdpTunnelShare(64, UdpTunnelRate.PerSecond.of(20_000, 25_000_000.bytes)),
                UdpTunnelShare(512, UdpTunnelRate.PerSecond.of(100_000, 125_000_000.bytes)),
                2.minutes,
            )
    }
}

/**
 * How fast tunnels may go. What is over the rate is dropped and counted, as a full socket buffer does it. Those who share one are each sure of
 * an even part of it, and use what the others leave.
 */
@ExperimentalHttpApi
public sealed interface UdpTunnelRate {
    /** As fast as the connection and the network carry it. */
    public data object Unlimited : UdpTunnelRate

    /** At most [datagrams] and [octets] of payload a second, of which a tenth of a second's may come at once. */
    @Value
    public class PerSecond private constructor(
        public val datagrams: Int,
        public val octets: ByteCount,
    ) : UdpTunnelRate {
        public companion object {
            /** @throws UdpTunnelLimitOutOfRange when either is below 1. */
            public fun of(
                datagrams: Int,
                octets: ByteCount,
            ): PerSecond {
                if (datagrams < 1) throw UdpTunnelLimitOutOfRange(datagrams.toString())
                if (octets < 1.bytes) throw UdpTunnelLimitOutOfRange(octets.toString())
                return PerSecond(datagrams, octets)
            }
        }
    }
}

/** A limit of a proxy's tunnels was given [given], which is not above zero. */
@ExperimentalHttpApi
public class UdpTunnelLimitOutOfRange internal constructor(
    public val given: String,
) : IllegalArgumentException("a limit of UDP tunnels is above zero: $given")
