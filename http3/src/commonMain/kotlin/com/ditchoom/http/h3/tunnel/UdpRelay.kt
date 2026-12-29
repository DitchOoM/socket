@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.bytes
import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.h3.DatagramQueueBound
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.PROTOCOL_WAIT
import com.ditchoom.http.h3.server.RelayPortsLeft
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Foreign
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.put
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

// All that an app sees of a relay, both ends: "Proxying Bound UDP in HTTP", draft-ietf-masque-connect-udp-listen-16. Experimental, and
// off unless a server turns it on.

/** Whether a UDP proxy also gives clients an address of its own, where others reach them (draft-ietf-masque-connect-udp-listen-16). */
@ExperimentalHttpApi
public sealed interface UdpRelayUse {
    /** It gives none: a request for one is answered 400, as a proxy without the draft does. The default. */
    public data object Off : UdpRelayUse

    /**
     * A client that [admission] lets in gets a UDP port of this server's, at [at]: what anybody sends there arrives at the client, behind
     * whatever router it is, and the client's answers leave from there.
     *
     * The relay sends only to an address that wrote to that very port first; before it wrote again no more than three times what came from it;
     * and to none the proxy's [UdpProxyUse.On.targets] refuse, though it wrote. It forgets who is silent. A client that also forges packets
     * from somebody's address can still have its own datagrams sent there, never more than it sends itself. The proxy's [UdpTunnelLimits] count a relay as a tunnel; [limits] are for what only a relay has.
     *
     * ```
     * val relay = UdpRelayUse.On(UdpRelayAddress.V4(IpAddress.V4(publicAddress)), UdpRelayPorts(Port(40_000), Port(49_999))) { ask ->
     *     if (ask.fields.hasGoodToken()) UdpTunnelAdmit.Allow else UdpTunnelAdmit.Refuse(Status(403))
     * }
     * Http3ServerOptions.Default.withUdpProxy(proxy.withRelay(relay))
     * ```
     */
    @Value
    public class On private constructor(
        public val at: UdpRelayAddress,
        /** The ports given out, one to a client. The firewall lets UDP in on all of them. */
        public val ports: UdpRelayPorts,
        public val admission: UdpRelayAdmission,
        public val limits: UdpRelayLimits,
    ) : UdpRelayUse {
        public constructor(at: UdpRelayAddress, ports: UdpRelayPorts, admission: UdpRelayAdmission) :
            this(at, ports, admission, UdpRelayLimits.Default)

        /** The ports of every relay that this gave. */
        internal val portsLeft = RelayPortsLeft()

        public fun withLimits(limits: UdpRelayLimits): On = On(at, ports, admission, limits)

        override fun toString(): String = "UdpRelayUse.On($at, $ports, $limits)"
    }
}

/** The public address clients are told: this server's own, or the one its router or cloud sends on to it with the same port. */
@ExperimentalHttpApi
public sealed interface UdpRelayAddress {
    @Value
    public class V4(
        public val ip: IpAddress.V4,
    ) : UdpRelayAddress

    @Value
    public class V6(
        public val ip: IpAddress.V6,
    ) : UdpRelayAddress

    /** One socket for both families, on one port. */
    @Value
    public class Both(
        public val v4: IpAddress.V4,
        public val v6: IpAddress.V6,
    ) : UdpRelayAddress
}

/**
 * The ports from [first] to [last], both included. A client gets one at random; a request tries a few dozen, so a range twice as large as
 * [UdpTunnelLimits.proxy]'s tunnels is one that never seems full.
 *
 * @throws UdpRelayPortsOutOfOrder when [last] is below [first].
 */
@ExperimentalHttpApi
@Value
public class UdpRelayPorts(
    public val first: Port,
    public val last: Port,
) {
    init {
        if (last.number < first.number) throw UdpRelayPortsOutOfOrder(first, last)
    }
}

/** The ports of a relay were given with the [last] below the [first]. */
@ExperimentalHttpApi
public class UdpRelayPortsOutOfOrder internal constructor(
    public val first: Port,
    public val last: Port,
) : IllegalArgumentException("no ports from $first to $last")

/** Decides about each address a client asks for. It may suspend; what it throws is answered 500. Another one than a tunnel's: who may reach out may not always be reached. */
@ExperimentalHttpApi
public fun interface UdpRelayAdmission {
    public suspend fun admit(ask: UdpRelayAsk): UdpTunnelAdmit
}

/** A client asks this server for an address. */
@ExperimentalHttpApi
public class UdpRelayAsk internal constructor(
    /** The proxy as the client named it. */
    public val authority: Authority,
    /** The request's fields: who asks. */
    public val fields: Fields,
    /** Where the client's packets come from. */
    public val client: SocketAddress,
) {
    override fun toString(): String = "UdpRelayAsk(from $client)"
}

/** What one client's address may use, beside its [UdpTunnelLimits]. */
@ExperimentalHttpApi
@Value
public class UdpRelayLimits private constructor(
    /** How many senders are remembered at once, 1 to 1,024. Past it a new one takes the place of one that shows no sign of receiving, or is dropped. */
    public val senders: Int,
    /** How many unknown senders are looked at in a second; what others send is dropped. */
    public val newSendersPerSecond: Int,
    /** How long a sender that says nothing is remembered: after it nothing is sent to it before it writes again. */
    public val senderSilence: Duration,
    /** How long an address nobody uses, in either direction, is kept. */
    public val idle: Duration,
    /**
     * How fast one address may go, each way by itself; what is over it is dropped. What the client sends also counts in all of
     * [UdpTunnelLimits]; what others send to it only in its connection's and its client's rate, never in the proxy's: strangers use up
     * nothing of other clients'. So the most that can arrive at the whole proxy is this for each relay there is.
     */
    public val rate: UdpTunnelRate,
) {
    /** @throws UdpTunnelLimitOutOfRange when [senders] is not 1 to 1,024. */
    public fun withSenders(senders: Int): UdpRelayLimits {
        if (senders !in 1..MOST_SENDERS) throw UdpTunnelLimitOutOfRange(senders.toString())
        return UdpRelayLimits(senders, newSendersPerSecond, senderSilence, idle, rate)
    }

    /** @throws UdpTunnelLimitOutOfRange when [perSecond] is below 1. */
    public fun withNewSendersPerSecond(perSecond: Int): UdpRelayLimits {
        if (perSecond < 1) throw UdpTunnelLimitOutOfRange(perSecond.toString())
        return UdpRelayLimits(senders, perSecond, senderSilence, idle, rate)
    }

    /** @throws UdpTunnelLimitOutOfRange when [silence] is not above zero, or has no end. */
    public fun withSenderSilence(silence: Duration): UdpRelayLimits {
        if (!silence.isPositive() || silence.isInfinite()) throw UdpTunnelLimitOutOfRange(silence.toString())
        return UdpRelayLimits(senders, newSendersPerSecond, silence, idle, rate)
    }

    /** [Duration.INFINITE] keeps it as long as the client's connection. @throws UdpTunnelLimitOutOfRange when [idle] is not above zero. */
    public fun withIdle(idle: Duration): UdpRelayLimits {
        if (!idle.isPositive()) throw UdpTunnelLimitOutOfRange(idle.toString())
        return UdpRelayLimits(senders, newSendersPerSecond, senderSilence, idle, rate)
    }

    /** [UdpTunnelRate.Unlimited] leaves only the rates of [UdpTunnelLimits]. */
    public fun withRate(rate: UdpTunnelRate): UdpRelayLimits = UdpRelayLimits(senders, newSendersPerSecond, senderSilence, idle, rate)

    public companion object {
        private const val MOST_SENDERS = 1_024

        /**
         * 64 senders, 50 new ones a second, each forgotten after two minutes of silence; an address unused for an hour ends. 5,000 datagrams
         * and 20 Mbit a second each way.
         */
        public val Default: UdpRelayLimits =
            UdpRelayLimits(64, 50, 2.minutes, 1.hours, UdpTunnelRate.PerSecond.of(5_000, 2_500_000.bytes))
    }
}

/** A client's ask for an address at [proxy]. */
@ExperimentalHttpApi
public class UdpRelayRequest private constructor(
    /** The proxy, at the other end of the HTTP/3 connection. */
    public val proxy: UdpProxyTemplate,
    /** Extra request fields, such as an `authorization` the proxy asks for. */
    public val fields: Fields,
    /** How long the proxy's answer may take once the request was sent. 15 seconds by default. */
    public val answerWait: Deadline,
    /** The datagrams held unread, of all senders together: past it the oldest is dropped and counted. */
    public val queue: DatagramQueueBound,
) {
    public constructor(proxy: UdpProxyTemplate) : this(proxy, Fields.Empty, Deadline.Within(PROTOCOL_WAIT), DatagramQueueBound.Default)

    public fun withFields(fields: Fields): UdpRelayRequest = UdpRelayRequest(proxy, fields, answerWait, queue)

    public fun withAnswerWait(wait: Deadline): UdpRelayRequest = UdpRelayRequest(proxy, fields, wait, queue)

    public fun withQueue(queue: DatagramQueueBound): UdpRelayRequest = UdpRelayRequest(proxy, fields, answerWait, queue)

    override fun toString(): String = "UdpRelayRequest($proxy)"
}

/** What became of a relay's datagrams until now, as the proxy saw it. */
@ExperimentalHttpApi
@Value
public class UdpRelayCounts internal constructor(
    /** The client's side: what went to it and what came from it. */
    public val datagrams: UdpTunnelCounts,
    /** Senders that were let in. */
    public val senders: Long,
    /** Datagrams of unknown senders that were dropped: too many new ones, no room to remember one more, or an address the proxy has nothing to do with. */
    public val sendersRefused: Long,
    /** Datagrams the client meant for an address that had not written first, or had been silent too long. Many of them: somebody tries to aim the relay. */
    public val toStrangers: Long,
    /** Datagrams the client meant for a sender that has to write again before more goes to it. */
    public val overAllowance: Long,
)

/** The relay [at] is open at [address], as this end's [role] says: given by this proxy, or got by this client. */
@ExperimentalHttpApi
@Value
public class UdpRelayOpened internal constructor(
    override val at: Where.Stream,
    public val role: H3Role,
    public val address: SocketAddress,
) : Fact(),
    UdpTunnelObserved {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("role", Shown(role.name))
        out.put("address", Foreign(address.toString()))
    }
}

/** This end, a client, got no address, for [why]. */
@ExperimentalHttpApi
@Value
public class UdpRelayNotGranted internal constructor(
    override val at: Where.Link,
    public val why: UdpTunnelNotOpened,
) : Fact(),
    UdpTunnelObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("why", Shown(why.toString()))
    }
}

/** What became of somebody who writes to a relay. */
@ExperimentalHttpApi
public enum class UdpRelaySenderStep {
    /** It wrote first, and may be answered now. */
    LetIn,

    /** The proxy has nothing to do with its address. */
    Refused,

    /** It was silent too long, or a new one took its place before it showed that it receives what is sent to it. */
    Forgotten,
}

/** This end, a proxy: [sender] wrote to the relay [at], and [step] says what became of it. What a report of abuse is held against. */
@ExperimentalHttpApi
@Value
public class UdpRelaySender internal constructor(
    override val at: Where.Stream,
    public val sender: SocketAddress,
    public val step: UdpRelaySenderStep,
) : Fact(),
    UdpTunnelObserved {
    override val level: Level get() = Level.Debug

    override fun write(out: FactWriter) {
        out.put("step", Shown(step.name))
        out.put("sender", Foreign(sender.toString()))
    }
}

/** This end, a proxy: the relay [at] is over, as [end] says, after [counts]. */
@ExperimentalHttpApi
@Value
public class UdpRelayClosed internal constructor(
    override val at: Where.Stream,
    public val end: End,
    public val counts: UdpRelayCounts,
) : Fact(),
    UdpTunnelObserved {
    override val level: Level get() = levelOf(end)

    override fun write(out: FactWriter) {
        out.put("end", end)
        counts.datagrams.write(out)
        out.put("senders", counts.senders)
        out.put("sendersRefused", counts.sendersRefused)
        out.put("toStrangers", counts.toStrangers)
        out.put("overAllowance", counts.overAllowance)
    }
}
