@file:OptIn(ExperimentalAtomicApi::class, EngineApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.loop.Loops
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.core.udp.HeardKeys
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.link.BoundLink
import com.ditchoom.quic.quiche.link.HeldLinks
import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.quic.quiche.toPeerKey
import com.ditchoom.sansio.EngineApi
import com.ditchoom.transport.NetworksHere
import com.ditchoom.transport.RouteAnswer
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.network.networkMonitor
import com.ditchoom.transport.routeAmong
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

private val READ_CLOSED = ReceiveResult.Refused(DatagramRefusal.LinkRefusal.Closed)
private val SEND_CLOSED = SendResult.Refused(DatagramRefusal.LinkRefusal.Closed)

/** The links the caller gave that a QUIC connection or listener holds now, by object identity: two readers of one link would take each other's datagrams. */
internal class GivenLinks {
    private val held = MutableStateFlow<List<DatagramLink>>(emptyList())

    /** The links held now, as a state a caller can await: a link leaves it once its claim let go. */
    val claimed: StateFlow<List<DatagramLink>> = held.asStateFlow()

    /** [link] for one connect or serve, or [GivenClaim.InUse] while another holds it. */
    fun claim(
        link: DatagramLink,
        local: PeerKey,
    ): GivenClaim {
        while (true) {
            val seen = held.value
            if (seen.any { it === link }) return GivenClaim.InUse
            if (held.compareAndSet(seen, seen + link)) return GivenClaim.Taken(GivenLink(link, local, this))
        }
    }

    fun release(link: DatagramLink) {
        while (true) {
            val seen = held.value
            if (seen.none { it === link }) return
            if (held.compareAndSet(seen, seen.filterNot { it === link })) return
        }
    }

    companion object {
        /** The claims of this process: a link is one QUIC role's at a time, whoever asks. */
        val Process = GivenLinks()
    }
}

/** What a claim of a given link answered. */
internal sealed interface GivenClaim {
    class Taken(
        val link: GivenLink,
    ) : GivenClaim

    data object InUse : GivenClaim
}

/**
 * The [DatagramLink] the caller gave, as its connection or listener uses it: every call goes straight to the caller's link, so nothing is copied and
 * nothing is pumped. What it adds is the claim (one QUIC role at a time) and the end: [close] lets the claim go and never closes the
 * caller's link, which the caller keeps; after it, nothing of ours touches the link again.
 */
@Published
internal class GivenLink(
    private val inner: DatagramLink,
    val local: PeerKey,
    registry: GivenLinks,
) : DatagramLink {
    val claim = LentClaim(inner, registry)
    private val closed = AtomicInt(0)

    init {
        claim.slotsMade(emptyList())
    }

    override val info get() = inner.info
    override val capability get() = inner.capability
    override val waits: LinkWaits get() = inner.waits
    override val roomWake get() = inner.roomWake
    override val sendWait get() = inner.sendWait
    override val pathEpoch get() = inner.pathEpoch

    override fun maxPayload(peer: PeerKey): PayloadLimit = inner.maxPayload(peer)

    override fun send(records: SendRecords): SendResult = if (closed.load() == 1) SEND_CLOSED else inner.send(records)

    override fun receive(into: ReceiveRecords): ReceiveResult = if (closed.load() == 1) READ_CLOSED else inner.receive(into)

    override fun forget(peer: PeerKey) {
        if (closed.load() == 0) inner.forget(peer)
    }

    /** The endpoint joined its loop: the claim is the io's from now on. */
    fun placed() {
        when (claim.start()) {
            is Start.Taken -> Unit
            is Start.EntryLetGo -> closed.store(1)
        }
    }

    fun probe(): SocketProbe = if (closed.load() == 1) SocketProbe.Closed else SocketProbe.Open

    /** Ends this use of the link, which stays open; a claim the io never started is given back too. */
    override fun close(): LinkClosed {
        if (closed.compareAndSet(0, 1)) {
            claim.closedUnstarted()
            claim.pumpEnded()
        }
        return LinkClosed.Closed
    }
}

/** The one link of a given link's endpoint, for its loop. */
internal fun StackSocket.Given.links(wake: () -> Unit): HeldLinks =
    HeldLinks(
        BoundLink(link, link.local),
        LinkLedger(),
        { link.probe() },
        unconnectedTo = peer,
        senders = if (peer == PeerKey.Unknown) HeardKeys.MANY else HeardKeys.ONE,
        wake = wake,
        onPlaced = link::placed,
    )

/** Whether [link] is one a connection's loop can serve: one that wakes it by a call. */
internal fun DatagramLink.isServedByCalls(): Boolean = waits is LinkWaits.Callbacks

/**
 * Connects to [peer] over [link], which the caller made and keeps, as [connectOverLent] does over a channel: one attempt, no race; the
 * connection never closes the link and never moves off it. A link that already carries a QUIC connection or listener, or whose waits the loop
 * cannot serve, is refused ([QuicRefusal.InUse.Channel], [QuicRefusal.Platform.LinkWaitNotServed]).
 */
internal suspend fun connectOverLink(
    link: DatagramLink,
    local: SocketAddress,
    peer: SocketAddress,
    identity: Host,
    options: QuicClientOptions,
    deadline: ConnectDeadline,
    factory: BufferFactory,
    loops: Loops,
    transport: TransportConfig = TransportConfig.Default,
): QuicConnect<CoreQuicConnection> {
    when (val verdict = clientVerdictOn(options)) {
        is OptionVerdict.Refused -> return QuicConnect.Refused(verdict.refusal)
        is OptionVerdict.Honoured -> Unit
    }
    if (!link.isServedByCalls()) return QuicConnect.Refused(QuicRefusal.Platform.LinkWaitNotServed)
    val dialed = Dialed.Endpoint(peer, Dial(identity, peer.port))
    when (val answer = transport.networks.routeAmong(dialed, transport.aroundVpnOr(QUIC_AROUND_VPN)) { NetworksHere.CannotChoose }) {
        is RouteAnswer.Refused -> return QuicConnect.NoAllowedNetwork(answer.failure)
        is RouteAnswer.By -> Unit
    }
    val given =
        when (val claimed = GivenLinks.Process.claim(link, local.toPeerKey())) {
            is GivenClaim.Taken -> claimed.link
            is GivenClaim.InUse -> return QuicConnect.Refused(QuicRefusal.InUse.Channel)
        }
    var handed = Handed.No
    try {
        val api =
            when (val loaded = quicheApiWithin(deadline)) {
                is LaneAnswer.Done -> loaded.value
                is LaneAnswer.Late -> return QuicConnect.Failed(publicEndOf(deadline.passedBeforeAnySend(loaded.held)))
            }
        val client =
            coreConnect(
                host = Host.Literal(peer.ip),
                port = peer.port.number,
                identity = identity,
                options = options,
                factory = factory,
                api = api,
                deadline = deadline,
                readPolicy = transport.readPolicy,
                writePolicy = transport.writePolicy,
                loops = loops,
                ride = ClientRide.Given(given),
                network = { transport.networkMonitor() },
            )
        return QuicConnect
            .Connected(
                client.connection.public(),
                com.ditchoom.quic.QuicCandidateRace
                    .Unopposed(peer),
            ).also {
                handed =
                    Handed.Yes
            }
    } finally {
        if (handed == Handed.No) {
            given.claim.entryFailed()
            withContext(NonCancellable) { given.claim.letGo(transport.clocks).let { } }
        }
    }
}

/** Serves on [link], which the caller made and keeps; the listener never closes it. Refused as [connectOverLink] is. */
internal suspend fun <C : QuicConnection> serveOverLink(
    serves: Serves<C>,
    link: DatagramLink,
    local: SocketAddress,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    factory: BufferFactory,
    transport: TransportConfig = TransportConfig.Default,
): QuicServe<CoreListener<C>> {
    if (!link.isServedByCalls()) return QuicServe.Refused(QuicRefusal.Platform.LinkWaitNotServed)
    val given =
        when (val claimed = GivenLinks.Process.claim(link, local.toPeerKey())) {
            is GivenClaim.Taken -> claimed.link
            is GivenClaim.InUse -> return QuicServe.Refused(QuicRefusal.InUse.Channel)
        }
    var handed = Handed.No
    try {
        val (api, stack) = OnSetupLane.run { quicheApi to netStack }
        val server =
            coreServeGiven(
                given,
                tls,
                serves.of(options),
                factory,
                api,
                transport.readPolicy,
                transport.writePolicy,
                config = ServerConfig(clocks = transport.clocks),
                clock = MonotonicClock,
                stack = stack,
            )
        return QuicServe.Serving(CoreListener(server, serves)).also { handed = Handed.Yes }
    } finally {
        if (handed == Handed.No) given.claim.entryFailed()
    }
}
