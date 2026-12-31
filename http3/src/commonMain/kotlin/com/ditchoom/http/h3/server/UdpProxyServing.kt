@file:OptIn(
    ExperimentalDatagramApi::class,
    ExperimentalSansIoApi::class,
    ExperimentalAtomicApi::class,
    InternalIoApi::class,
    EngineApi::class,
)

package com.ditchoom.http.h3.server

import com.ditchoom.address.Dial
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.Authority
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.ResetWhy
import com.ditchoom.http.h3.SectionToSend
import com.ditchoom.http.h3.client.Http3Settings
import com.ditchoom.http.h3.client.PeerSwitch
import com.ditchoom.http.h3.fieldsOfSection
import com.ditchoom.http.h3.resetQuietly
import com.ditchoom.http.h3.tunnel.ContentField
import com.ditchoom.http.h3.tunnel.PathRead
import com.ditchoom.http.h3.tunnel.PayloadSink
import com.ditchoom.http.h3.tunnel.PayloadTaken
import com.ditchoom.http.h3.tunnel.RateAnswer
import com.ditchoom.http.h3.tunnel.TunnelClient
import com.ditchoom.http.h3.tunnel.TunnelEntry
import com.ditchoom.http.h3.tunnel.TunnelLedger
import com.ditchoom.http.h3.tunnel.TunnelOver
import com.ditchoom.http.h3.tunnel.TunnelRateGate
import com.ditchoom.http.h3.tunnel.TunnelRates
import com.ditchoom.http.h3.tunnel.UdpProxyUse
import com.ditchoom.http.h3.tunnel.UdpRelayAsk
import com.ditchoom.http.h3.tunnel.UdpRelayUse
import com.ditchoom.http.h3.tunnel.UdpTunnelAdmit
import com.ditchoom.http.h3.tunnel.UdpTunnelAsk
import com.ditchoom.http.h3.tunnel.UdpTunnelClosed
import com.ditchoom.http.h3.tunnel.UdpTunnelCore
import com.ditchoom.http.h3.tunnel.UdpTunnelHolder
import com.ditchoom.http.h3.tunnel.UdpTunnelOpened
import com.ditchoom.http.h3.tunnel.UdpTunnelRefusal
import com.ditchoom.http.h3.tunnel.UdpTunnelTally
import com.ditchoom.http.h3.tunnel.UdpTunnelTargets
import com.ditchoom.http.h3.tunnel.UdpTunnels
import com.ditchoom.http.h3.tunnel.saysBind
import com.ditchoom.http.h3.tunnel.tellTunnel
import com.ditchoom.http.h3.webtransport.LinkDatagrams
import com.ditchoom.http.h3.webtransport.PeerDatagramRoom
import com.ditchoom.http.h3.webtransport.handOverBoth
import com.ditchoom.http.h3.webtransport.peerDatagramRoom
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramDrop
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.DialAnswer
import com.ditchoom.transport.DialCheck
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.udp.DatagramSendOptions
import com.ditchoom.udp.OnePeerDatagramChannel
import com.ditchoom.udp.openUdp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Makes a proxy's socket to a target: a connected UDP one, resolved, judged by the config's dial check, and owned by the scope. */
internal fun interface UdpTargetOpener {
    suspend fun open(
        scope: ConnectionScope,
        target: Dial.HostPort,
        config: TransportConfig,
    ): Outcome<OnePeerDatagramChannel, Failure>

    companion object {
        /** [openUdp]. The channel drops a packet over [LONGEST_FROM_TARGET], a jumbo frame's: no datagram of the connection carries it. */
        val Udp =
            UdpTargetOpener { scope, target, config ->
                scope.openUdp(target, receiveBufferSize = LONGEST_FROM_TARGET, config = config)
            }

        private val LONGEST_FROM_TARGET: ByteCount = 9_216.bytes
    }
}

/**
 * One connection's UDP proxying (RFC 9298 section 3.1), for [use]: judges each `connect-udp` request, opens a socket to its target and carries
 * datagrams between the two until the tunnel is over. The request's coroutine owns all of it, so a tunnel leaves nothing behind.
 */
internal class UdpProxyServing(
    private val use: UdpProxyUse.On,
    private val link: QuicLink,
    private val config: TransportConfig,
    private val clientSettings: ClientSettings,
    private val tunnels: UdpTunnels,
    private val opener: UdpTargetOpener,
    relayOpener: UdpRelayOpener,
    /** Ends the connection for a violation of the client's that is the whole connection's. */
    private val violated: suspend (Http3Violation) -> Unit,
) {
    private val rate = TunnelRateGate(use.limits.connection.rate)
    private val dialConfig = config.withDialCheck(checkOf(use.targets, config.dialCheck))
    private val relaying: Relaying =
        when (val relay = use.relay) {
            UdpRelayUse.Off -> Relaying.Off
            is UdpRelayUse.On -> Relaying.On(relay, UdpRelayServing(relay, use.targets, link, dialConfig, relayOpener, violated))
        }

    /** Serves the request on [stream], whose decoded [fields] [reader] read; [encode] makes its answer. Returns once the tunnel is over. */
    suspend fun serve(
        stream: H3Stream,
        reader: Http3StreamReader,
        fields: List<QpackHeaderField>,
        authority: Authority,
        encode: suspend (List<QpackHeaderField>) -> SectionToSend,
    ) {
        val answering = TunnelAnswering(stream, encode, link.watch, use.limits)
        val settings =
            when (val seen = clientSettings.await()) {
                ClientSettingsSeen.NotInTime ->
                    return answering.reset(UdpTunnelRefusal.SettingsTooLate, Http3ErrorCode.REQUEST_REJECTED, ResetWhy.SettingsNotInTime)
                is ClientSettingsSeen.Got -> seen.settings
            }
        val content = ContentField.of(fields.asSequence().map { it.name })
        if (content != ContentField.None) {
            // RFC 9297 section 3.2: the message is malformed.
            return answering.reset(UdpTunnelRefusal.WithContent(content), Http3ErrorCode.MESSAGE_ERROR, ResetWhy.Cancelled)
        }
        val carried =
            when (val datagrams = datagramsFor(settings)) {
                is LinkDatagrams.Negotiated -> datagrams
                LinkDatagrams.NotNegotiated -> return answering.status(UdpTunnelRefusal.ClientLacksDatagrams, 501)
            }
        val wish =
            when (val read = use.path.read(fields.firstOrNull { it.name == ":path" }?.value ?: "")) {
                is PathRead.Target -> Wish.Tunnel(read.target)
                PathRead.Anyone ->
                    when (val relay = relaying) {
                        is Relaying.On ->
                            if (saysBind(fields)) Wish.Relay(relay) else return answering.status(UdpTunnelRefusal.BadTarget, 400)
                        Relaying.Off -> return answering.status(UdpTunnelRefusal.BadTarget, 400)
                    }
                PathRead.NotThisPath -> return answering.status(UdpTunnelRefusal.OtherPath, 404)
                PathRead.BadTarget -> return answering.status(UdpTunnelRefusal.BadTarget, 400)
            }
        val place =
            when (val entry = tunnels.enter(use.limits.connection.tunnels)) {
                is TunnelEntry.Entered -> entry.place
                TunnelEntry.Full -> return answering.full(UdpTunnelHolder.Connection)
                TunnelEntry.Closing ->
                    return stream.resetQuietly(Http3ErrorCode.REQUEST_REJECTED, ResetWhy.RejectedAfterGoAway)
            }
        try {
            val admitted =
                try {
                    admit(wish, authority, fieldsOfSection(BufferFactory.managed(), fields), carried.endpoint.peer)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (thrown: Throwable) {
                    return answering.status(UdpTunnelRefusal.AdmissionThrew(thrown), 500)
                }
            when (admitted) {
                UdpTunnelAdmit.Allow -> Unit
                is UdpTunnelAdmit.Refuse -> {
                    val status = admitted.status.code
                    return answering.status(UdpTunnelRefusal.NotAdmitted, if (status in 400..599) status else 403)
                }
            }
            // Counted once admitted, or whom the app turns away would take the places of those it lets in.
            when (val entry = use.ledger.enter(TunnelClient.of(carried.endpoint.peer.ip), rate, wish.ways, link.clock.now().raw)) {
                is TunnelLedger.Entry.Full -> answering.full(entry.whose)
                is TunnelLedger.Entry.Entered ->
                    try {
                        val rates = TunnelRates(rate, entry.place.ofClient, entry.place.ofProxy, link.clock)
                        connectionScope(dialConfig, whenCancelled = Shutdown.Immediate) {
                            when (wish) {
                                is Wish.Relay -> wish.on.serving.serve(this, stream, reader, answering, carried, place, rates)
                                is Wish.Tunnel ->
                                    opener.open(this, wish.target, dialConfig).fold(
                                        { channel ->
                                            if (isOurOwn(channel)) {
                                                answering.status(UdpTunnelRefusal.AddressNotAllowed, 403, ProxyError.Prohibited)
                                            } else {
                                                tunnel(stream, reader, answering, carried, channel, wish.target, place, rates)
                                            }
                                        },
                                        { answering.notOpened(it) },
                                    )
                            }
                        }
                    } finally {
                        use.ledger.leave(entry.place, link.clock.now().raw)
                    }
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { stream.resetQuietly(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled) }
            throw cancelled
        } finally {
            tunnels.leave(place)
        }
    }

    private suspend fun admit(
        wish: Wish,
        authority: Authority,
        fields: Fields,
        client: SocketAddress,
    ): UdpTunnelAdmit =
        when (wish) {
            is Wish.Tunnel -> use.admission.admit(UdpTunnelAsk(wish.target, authority, fields, client))
            is Wish.Relay ->
                wish.on.use.admission
                    .admit(UdpRelayAsk(authority, fields, client))
        }

    /** What a request asks for. */
    private sealed interface Wish {
        /** Each is sure of a part of the rates. */
        val ways: Int

        class Tunnel(
            val target: Dial.HostPort,
        ) : Wish {
            override val ways: Int get() = TunnelRates.WAYS_OF_A_TUNNEL
        }

        class Relay(
            val on: Relaying.On,
        ) : Wish {
            override val ways: Int get() = TunnelRates.WAYS_OF_A_RELAY
        }
    }

    /** Whether this proxy gives addresses of its own. */
    private sealed interface Relaying {
        data object Off : Relaying

        class On(
            val use: UdpRelayUse.On,
            val serving: UdpRelayServing,
        ) : Relaying
    }

    /** The connection's datagrams, when the client takes HTTP datagrams in them (RFC 9297 section 2.1.1). */
    private fun datagramsFor(client: Http3Settings): LinkDatagrams {
        if (client.h3Datagram != PeerSwitch.On) return LinkDatagrams.NotNegotiated
        return when (val room = link.peerDatagramRoom()) {
            is PeerDatagramRoom.Negotiated -> room.datagrams
            PeerDatagramRoom.NotNegotiated, is PeerDatagramRoom.ConnectionEnded -> LinkDatagrams.NotNegotiated
        }
    }

    /** Whether [channel] leads back to this machine, or may: a packet to its public address leaves from that very address. */
    private fun isOurOwn(channel: OnePeerDatagramChannel): Boolean =
        when (use.targets) {
            UdpTunnelTargets.PublicOnly ->
                channel.localAddress.fold({
                    it.ip.unmapped().withoutZone() ==
                        channel.peer.ip
                            .unmapped()
                            .withoutZone()
                }, { true })
            is UdpTunnelTargets.Checked -> false
        }

    private suspend fun tunnel(
        stream: H3Stream,
        reader: Http3StreamReader,
        answering: TunnelAnswering,
        carried: LinkDatagrams.Negotiated,
        channel: OnePeerDatagramChannel,
        target: Dial.HostPort,
        place: UdpTunnels.Place,
        rates: TunnelRates,
    ) {
        val activity = TunnelActivity(link.clock)
        val core = UdpTunnelCore(link, stream.streamId, carried, Outward(channel, rates, activity))
        // Before the answer goes out: a datagram the client sends on receiving it is already routed.
        core.begin()
        if (!answering.granted()) return core.settle(TunnelOver.Cancelled)
        try {
            reader.release()
            val raw = stream.handOverBoth()
            place.core.complete(core)
            link.watch.tellTunnel { UdpTunnelOpened(Where.Stream(it, stream.streamId.id), H3Role.Server, target) }
            coroutineScope {
                launch { inward(channel, core, activity, rates) }
                launch { activity.endWhenIdle(core, use.limits.idle) }
                core.run(raw, violated)
                coroutineContext.job.cancelChildren()
            }
        } finally {
            core.settle(TunnelOver.Cancelled)
            val end = core.endNow()
            link.watch.tellTunnel { UdpTunnelClosed(Where.Stream(it, stream.streamId.id), end, core.tally.counts()) }
        }
    }

    /** Everything [channel] receives goes into the tunnel; its end is the tunnel's. */
    private suspend fun inward(
        channel: OnePeerDatagramChannel,
        core: UdpTunnelCore,
        activity: TunnelActivity,
        rates: TunnelRates,
    ) {
        val closed =
            channel.receiveEach { datagram ->
                val payload = datagram.unguarded()
                activity.seen()
                when (rates.ask(payload.remaining())) {
                    RateAnswer.Goes -> core.send(payload).let { }
                    RateAnswer.TooFast ->
                        core.tally.sendsDropped
                            .addAndFetch(1L)
                            .let { }
                }
            }
        core.settle(TunnelOver.targetGone(closed.end))
    }

    /** What comes out of the tunnel goes to the target, from the connection's own reader: its send never waits. */
    private class Outward(
        private val channel: OnePeerDatagramChannel,
        private val rates: TunnelRates,
        private val activity: TunnelActivity,
    ) : PayloadSink {
        override val tally = UdpTunnelTally()

        override fun take(payload: ReadBuffer): PayloadTaken {
            activity.seen()
            if (rates.ask(payload.remaining()) == RateAnswer.TooFast) return PayloadTaken.Dropped
            return when (val sent = channel.send(payload, NEVER_FRAGMENTED)) {
                DatagramSend.Sent -> PayloadTaken.Taken
                // The system refused the socket itself, not this datagram for want of room.
                is DatagramSend.Failed -> PayloadTaken.TargetGone
                is DatagramSend.Dropped ->
                    when (sent.reason) {
                        DatagramDrop.Unreachable, DatagramDrop.Closed -> PayloadTaken.TargetGone
                        // RFC 9298 section 3.1: overly large datagrams are silently dropped.
                        DatagramDrop.Full, DatagramDrop.TooBig -> PayloadTaken.Dropped
                    }
            }
        }

        override fun over() = Unit

        private companion object {
            /** RFC 9298 section 3.1: no fragmentation on the way. ECN stays unset, as section 6.2 wants. */
            val NEVER_FRAGMENTED = DatagramSendOptions.Default.withFragmentation(Fragmentation.Forbidden)
        }
    }
}

/** Whether this connection proxies UDP. */
internal sealed interface UdpProxying {
    data object Off : UdpProxying

    class On(
        val serving: UdpProxyServing,
    ) : UdpProxying
}

/** The check [targets] ask for and, behind it, the one the app's config has. */
private fun checkOf(
    targets: UdpTunnelTargets,
    ofConfig: DialCheck,
): DialCheck {
    val first =
        when (targets) {
            UdpTunnelTargets.PublicOnly -> DialCheck.PublicAddressesOnly
            is UdpTunnelTargets.Checked -> targets.check
        }
    if (ofConfig === DialCheck.None) return first
    return DialCheck { dial ->
        when (val answer = first.check(dial)) {
            DialAnswer.Allow -> ofConfig.check(dial)
            is DialAnswer.Refuse -> answer
        }
    }
}
