@file:OptIn(ExperimentalDatagramApi::class, ExperimentalSansIoApi::class, ExperimentalAtomicApi::class, EngineApi::class)

package com.ditchoom.http.h3.server

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.address.Stack
import com.ditchoom.address.untranslated
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.h3.CapsuleTaken
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.tunnel.CONNECT_UDP_BIND
import com.ditchoom.http.h3.tunnel.CONNECT_UDP_BIND_ON
import com.ditchoom.http.h3.tunnel.DatagramTaken
import com.ditchoom.http.h3.tunnel.Heard
import com.ditchoom.http.h3.tunnel.Met
import com.ditchoom.http.h3.tunnel.PROXY_PUBLIC_ADDRESS
import com.ditchoom.http.h3.tunnel.PayloadTaken
import com.ditchoom.http.h3.tunnel.RateAnswer
import com.ditchoom.http.h3.tunnel.RelayContexts
import com.ditchoom.http.h3.tunnel.RelayForm
import com.ditchoom.http.h3.tunnel.RelayPeer
import com.ditchoom.http.h3.tunnel.TunnelCore
import com.ditchoom.http.h3.tunnel.TunnelOver
import com.ditchoom.http.h3.tunnel.TunnelRates
import com.ditchoom.http.h3.tunnel.UdpRelayAddress
import com.ditchoom.http.h3.tunnel.UdpRelayClosed
import com.ditchoom.http.h3.tunnel.UdpRelayCounts
import com.ditchoom.http.h3.tunnel.UdpRelayOpened
import com.ditchoom.http.h3.tunnel.UdpRelaySender
import com.ditchoom.http.h3.tunnel.UdpRelaySenderStep
import com.ditchoom.http.h3.tunnel.UdpRelayUse
import com.ditchoom.http.h3.tunnel.UdpTunnelRefusal
import com.ditchoom.http.h3.tunnel.UdpTunnelTargets
import com.ditchoom.http.h3.tunnel.UdpTunnels
import com.ditchoom.http.h3.tunnel.publicAddressField
import com.ditchoom.http.h3.tunnel.tellTunnel
import com.ditchoom.http.h3.webtransport.LinkDatagrams
import com.ditchoom.http.h3.webtransport.handOverBoth
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.SystemEntropy
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.DialTransport
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.admitWithin
import com.ditchoom.udp.AnyPeerDatagramChannel
import com.ditchoom.udp.bindUdp
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Makes a relay's socket on one port: bound, for any peer, and owned by the scope. */
internal fun interface UdpRelayOpener {
    suspend fun open(
        scope: ConnectionScope,
        at: BindTo,
        config: TransportConfig,
    ): Outcome<AnyPeerDatagramChannel, Failure>

    companion object {
        /** [bindUdp]. The channel drops a packet over [LONGEST_FROM_SENDER], a jumbo frame's: no datagram of the connection carries it. */
        val Udp = UdpRelayOpener { scope, at, config -> scope.bindUdp(at, receiveBufferSize = LONGEST_FROM_SENDER, config = config) }

        private val LONGEST_FROM_SENDER: ByteCount = 9_216.bytes
    }
}

/** What looking for a free port came to. */
private sealed interface RelayPort {
    class Got(
        val channel: AnyPeerDatagramChannel,
        val port: Port,
    ) : RelayPort

    /** Every one that was tried is taken. */
    data object NoneFree : RelayPort

    /** The system gives no socket, whichever port is asked for. */
    data object NoSocket : RelayPort
}

/**
 * One client's address at this proxy (draft-ietf-masque-connect-udp-listen-16 section 8): a port of its own, and the relay between it and the
 * client's request stream until that is over. The request's coroutine owns all of it. Judged and counted before by [UdpProxyServing].
 */
internal class UdpRelayServing(
    private val relay: UdpRelayUse.On,
    private val targets: UdpTunnelTargets,
    private val link: QuicLink,
    /** The connection's config with the check of the proxy's targets in it. */
    private val config: TransportConfig,
    private val opener: UdpRelayOpener,
    private val violated: suspend (Http3Violation) -> Unit,
) {
    suspend fun serve(
        scope: ConnectionScope,
        stream: H3Stream,
        reader: Http3StreamReader,
        answering: TunnelAnswering,
        carried: LinkDatagrams.Negotiated,
        place: UdpTunnels.Place,
        rates: TunnelRates,
    ) = when (val port = portFor(scope)) {
        is RelayPort.Got -> relay(stream, reader, answering, carried, place, rates, port)
        RelayPort.NoneFree -> answering.status(UdpTunnelRefusal.NoFreePort, 503, ProxyError.TooMany)
        RelayPort.NoSocket -> answering.status(UdpTunnelRefusal.NoSocket, 503, ProxyError.Internal)
    }

    /** A free port of the range, from a place in it nobody can guess on; one that was given back a moment ago only when no other is free. */
    private suspend fun portFor(scope: ConnectionScope): RelayPort {
        val ports = relay.ports
        val many = ports.last.number - ports.first.number + 1
        val start = SystemEntropy.shared.nextInt().mod(many)
        // Spread over the range, so that a run of taken ports is not tried one after the other.
        val step = maxOf(1, many / MOST_TRIES)
        val tried = List(minOf(many, MOST_TRIES)) { Port(ports.first.number + (start + it * step) % many) }
        val now = link.clock.now().raw
        val (resting, rested) = tried.partition { relay.portsLeft.rests(it, now) }
        for (port in rested + resting) {
            val open = opener.open(scope, BindTo.anyAddress(port, stackOf(relay.at)), config)
            open.fold({ return RelayPort.Got(it, port) }) { failed ->
                if (failed !is NotBound || failed.why !is TransportFailure.Listen.AddressInUse) return RelayPort.NoSocket
            }
        }
        return RelayPort.NoneFree
    }

    private suspend fun relay(
        stream: H3Stream,
        reader: Http3StreamReader,
        answering: TunnelAnswering,
        carried: LinkDatagrams.Negotiated,
        place: UdpTunnels.Place,
        rates: TunnelRates,
        port: RelayPort.Got,
    ) {
        val quarterId = stream.streamId.id / 4
        val activity = TunnelActivity(link.clock)
        val socket = RelaySocket(port.channel, relay.limits, quarterId, ::judge, link.clock, link.bufferFactory)
        val contexts = RelayContexts<RelaySender>(H3Role.Server, quarterId, relay.limits.senders)
        val ofRelay = rates.OfRelay(relay.limits.rate)
        val toSenders = ToSenders(socket, contexts, ofRelay, activity)
        val core = TunnelCore(link, stream.streamId, carried, toSenders)
        val addresses = addressesOf(relay.at, port.port)
        core.begin()
        val granted =
            answering.granted(
                QpackHeaderField(CONNECT_UDP_BIND, CONNECT_UDP_BIND_ON),
                QpackHeaderField(PROXY_PUBLIC_ADDRESS, publicAddressField(addresses)),
            )
        if (!granted) return core.settle(TunnelOver.Cancelled)
        try {
            reader.release()
            val raw = stream.handOverBoth()
            place.core.complete(core)
            link.watch.tellTunnel { UdpRelayOpened(Where.Stream(it, stream.streamId.id), H3Role.Server, addresses.first()) }
            val toClient = ToClient(stream, core, contexts, ofRelay, activity)
            coroutineScope {
                launch { core.settle(TunnelOver.targetGone(socket.receive(toClient))) }
                launch { socket.judges(toClient) }
                launch { socket.forgetsTheSilent(toClient) }
                launch { activity.endWhenIdle(core, relay.limits.idle) }
                core.run(raw, violated)
                coroutineContext.job.cancelChildren()
            }
        } finally {
            core.settle(TunnelOver.Cancelled)
            socket.over()
            relay.portsLeft.leave(port.port, link.clock.now().raw, relay.limits.senderSilence.inWholeNanoseconds)
            val end = core.endNow()
            link.watch.tellTunnel {
                val counts =
                    UdpRelayCounts(core.tally.counts(), socket.sendersLetIn, socket.refused, toSenders.strangers, toSenders.overAllowance)
                UdpRelayClosed(Where.Stream(it, stream.streamId.id), end, counts)
            }
        }
    }

    /** What a tunnel's target is asked: the proxy's check and the config's, and that it is not this proxy itself. */
    @OptIn(InternalSocketApi::class)
    private suspend fun judge(sender: SocketAddress): RelayVerdict {
        val ip = sender.ip.untranslated()
        if (targets === UdpTunnelTargets.PublicOnly &&
            addressesOf(relay.at, sender.port).any { it.ip.untranslated() == ip }
        ) {
            return RelayVerdict.Refused
        }
        return try {
            config.admitWithin(sender, Dial(Host.Literal(sender.ip), sender.port), DialTransport.Datagram)
            RelayVerdict.Allowed
        } catch (_: TransportException) {
            RelayVerdict.Refused
        }
    }

    /** What comes out of the client's tunnel goes to those who wrote first: whom a datagram is for is looked up among them, never made. */
    internal class ToSenders(
        private val socket: RelaySocket,
        contexts: RelayContexts<RelaySender>,
        private val rates: TunnelRates.OfRelay,
        private val activity: TunnelActivity,
    ) : RelayForm<RelaySender>(contexts) {
        private val toStrangers = AtomicLong(0)
        private val over = AtomicLong(0)
        val strangers: Long get() = toStrangers.load()
        val overAllowance: Long get() = over.load()

        override fun meet(address: SocketAddress): Met<RelaySender> {
            val key = RelayPeer.keyOf(address)
            return socket.find(key.hi, RelayPeer.mappedLo(key), key.port, { Met.Known(it) }, { Met.Nobody })
        }

        override fun named(
            hi: Long,
            lo: Long,
            port: Int,
            datagram: ReadBuffer,
            at: Int,
        ): DatagramTaken = socket.find(hi, lo, port, { payload(it, datagram) }, { stranger() })

        private fun stranger(): PayloadTaken {
            toStrangers.addAndFetch(1L).let { }
            return PayloadTaken.Dropped
        }

        override fun payload(
            peer: RelaySender,
            payload: ReadBuffer,
        ): PayloadTaken {
            if (rates.leaving(payload.remaining()) == RateAnswer.TooFast) return PayloadTaken.Dropped
            return when (socket.send(peer, payload)) {
                RelaySent.Sent -> PayloadTaken.Taken.also { activity.seen() }
                RelaySent.Dropped -> PayloadTaken.Dropped
                RelaySent.OverAllowance -> PayloadTaken.Dropped.also { over.addAndFetch(1L).let { } }
                RelaySent.Forgotten -> again(peer, payload)
                RelaySent.Closed -> PayloadTaken.TargetGone
            }
        }

        /** [gone] was forgotten. A context stands for an address, so its payload is for whoever is known there now, if somebody is. */
        private fun again(
            gone: RelaySender,
            payload: ReadBuffer,
        ): PayloadTaken {
            val key = gone.key
            return socket.find(
                key.hi,
                RelayPeer.mappedLo(key),
                key.port,
                { if (it === gone) stranger() else payload(it, payload) },
                { stranger() },
            )
        }

        /** The client takes nobody new: whom it knows it goes on hearing. */
        override fun anyoneClosed(): CapsuleTaken<TunnelOver> = CapsuleTaken.GoOn

        override fun over() = Unit
    }

    /** What senders write goes to the client. */
    private inner class ToClient(
        private val stream: H3Stream,
        private val core: TunnelCore,
        private val contexts: RelayContexts<RelaySender>,
        private val rates: TunnelRates.OfRelay,
        private val activity: TunnelActivity,
    ) : RelayListener {
        override fun mayCall(from: SocketAddress): Boolean =
            contexts.takesAnyone && (targets !== UdpTunnelTargets.PublicOnly || from.port.number !in REFLECTING)

        override fun received(
            sender: RelaySender,
            payload: ReadBuffer,
        ) {
            activity.seen()
            // One that answers stays for a while: a context of its own saves its address in every datagram, unless the client offered one.
            if (sender.hasAnswered() && sender.takeOffer()) heard(contexts.offer(sender))
            if (rates.arriving(payload.remaining()) == RateAnswer.TooFast) return dropped()
            contexts.wayTo(sender, { core.send(payload, it).let { } }, { dropped() })
        }

        private fun dropped() {
            core.tally.sendsDropped
                .addAndFetch(1L)
                .let { }
        }

        override fun sender(
            address: SocketAddress,
            step: UdpRelaySenderStep,
        ) = link.watch.tellTunnel { UdpRelaySender(Where.Stream(it, stream.streamId.id), address, step) }

        override fun forgotten(sender: RelaySender) = heard(contexts.forget(sender))

        private fun heard(what: Heard<RelaySender>) {
            if (what === Heard.Unread) core.settle(RelayForm.unread(contexts))
        }
    }

    private companion object {
        /**
         * Ports whose services answer whoever is forged with more than they were asked (RFC 9308 section 8.1): somebody would have them pour
         * it on a relay's client, and nobody calls from one.
         */
        val REFLECTING = setOf(53, 123, 1_900, 5_353, 11_211)

        /** The ports of the range one request tries. */
        const val MOST_TRIES = 32

        fun stackOf(at: UdpRelayAddress): Stack =
            when (at) {
                is UdpRelayAddress.V4 -> Stack.V4Only
                is UdpRelayAddress.V6 -> Stack.V6Only
                is UdpRelayAddress.Both -> Stack.Dual
            }

        fun addressesOf(
            at: UdpRelayAddress,
            port: Port,
        ): List<SocketAddress> =
            when (at) {
                is UdpRelayAddress.V4 -> listOf(at.ip)
                is UdpRelayAddress.V6 -> listOf(at.ip)
                is UdpRelayAddress.Both -> listOf<IpAddress>(at.v4, at.v6)
            }.map { SocketAddress(it.withoutZone(), port) }
    }
}
