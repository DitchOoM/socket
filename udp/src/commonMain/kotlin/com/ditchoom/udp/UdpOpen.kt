@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:MustUseReturnValues
@file:OptIn(ExperimentalDatagramApi::class, ExperimentalSansIoApi::class, ExperimentalContracts::class, ProtocolAuthor::class)

package com.ditchoom.udp

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.BindAddress
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.IoDsl
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLayer
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.LinkBesideVpn
import com.ditchoom.io.datagram.LinkDialRefused
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.Described
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.tell
import com.ditchoom.transport.AttemptVerdict
import com.ditchoom.transport.ConnectPacing
import com.ditchoom.transport.ConnectionNetwork
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.DialTransport
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkHold
import com.ditchoom.transport.NetworkTaken
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.OnNetwork
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.UdpNotOpened
import com.ditchoom.transport.VpnSeen
import com.ditchoom.transport.admitWithin
import com.ditchoom.transport.connectRace
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.endpointsOf
import com.ditchoom.transport.mayBind
import com.ditchoom.transport.networkInTime
import com.ditchoom.transport.on
import com.ditchoom.transport.udpDialEnd
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

// UDP channels on an owner (`ConnectionScope`): `bindUdp`, `openUdp` and `bindUdpMulticast`, each in three forms, as `connectTcp`
// and `openDatagramLink` have. The plain form answers the channel, which ends with the owner (or at once through `close(how)`); the
// block form on the owner runs a block on it and ends it with the block; the block form with no owner makes one for the block. The
// ownership is the link's (`OwnedUdp`): a channel's send never waits: the system took the datagram or it was dropped, so nothing is queued and its
// report is always clean. The channel's memory comes from `config.bufferFactory`.

/** A channel its owner holds: what [close] with a [Shutdown] finds. */
internal interface OwnedChannel {
    val owned: OwnedUdp
}

/** What a channel is, to its owner: no queue (its send never waits: the system took it or it was dropped), one socket. */
private class ChannelBody(
    private val channel: Datagrams,
    private val on: ChannelOn,
) : UdpBody {
    override fun flushQueued(): Flush = Flush.Drained

    override fun queuedNow(): List<PeerNotSent> = emptyList()

    override fun discardQueued() = Unit

    override fun closeSockets(): Failure? =
        try {
            channel.close()
            if (on is ChannelOn.Chosen) on.network.over(LinkFailures.weClosed)
            if (channel is DropsWhatIsCut) channel.cut.tellRest()
            null
        } catch (t: Throwable) {
            End.Threw(t)
        }

    private val gone = if (channel is TellsWhenGone) channel.gone else SocketGone().apply { tell() }

    override val isGone: Boolean get() = gone.isGone

    override suspend fun awaitGone() = gone.await()
}

/** The network a channel's socket was put on. */
private sealed interface ChannelOn {
    /** None: the system routes it. */
    data object NoChoice : ChannelOn

    class Chosen(
        val network: OnNetwork,
    ) : ChannelOn
}

/** The network a channel goes on over, and what came up beside it. */
private class BesideWhich(
    private val network: ConnectionNetwork,
    private val vpn: VpnSeen,
) : Described {
    override fun describe(out: FactWriter) {
        out.put("network", Shown(network.toString()))
        out.put("vpn", Shown(vpn.name))
    }
}

/** What [step] came to, told as the loss of the network when the channel ended for that. */
private fun ChannelOn.told(step: ReceiveStep): ReceiveStep =
    if (this is ChannelOn.Chosen && step is DatagramReceipt.Closed) DatagramReceipt.Closed(network.lostOr(step.end)) else step

private class OwnedAnyPeer(
    private val inner: AnyPeerDatagramChannel,
    override val owned: OwnedUdp,
    private val on: ChannelOn,
) : AnyPeerDatagramChannel by inner,
    OwnedChannel {
    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep = on.told(inner.receiveStep(handler))

    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
    ): DatagramSend = send(to, payload, DatagramSendOptions.Default)

    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend = owned.afterSend(inner.send(to, payload, options))

    override fun close() {
        owned.closeNow()
    }
}

private class OwnedOnePeer(
    private val inner: OnePeerDatagramChannel,
    override val owned: OwnedUdp,
    private val on: ChannelOn,
) : OnePeerDatagramChannel by inner,
    OwnedChannel {
    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep = on.told(inner.receiveStep(handler))

    override fun send(payload: ReadBuffer): DatagramSend = send(payload, DatagramSendOptions.Default)

    override fun send(
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend = owned.afterSend(inner.send(payload, options))

    override fun close() {
        owned.closeNow()
    }
}

private class OwnedMulticast(
    private val inner: MulticastDatagramChannel,
    override val owned: OwnedUdp,
) : MulticastDatagramChannel by inner,
    OwnedChannel {
    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
    ): DatagramSend = send(to, payload, DatagramSendOptions.Default)

    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend = owned.afterSend(inner.send(to, payload, options))

    override fun close() {
        owned.closeNow()
    }
}

/**
 * Ends this channel on its own, [how], and answers its report: [ShutdownReport.Clean.Confirmed] for a channel that sent nothing and [ShutdownReport.Clean.HandedOver] of one once
 * it sent a datagram (its sends are not queued, and nobody sees a datagram arrive), unless the close itself failed, or the socket was still held at the limit. The channel leaves its owner. Safe to call twice.
 *
 * It returns once the system has the socket back, so the same port can be bound again at once. That takes a receive that is waiting a
 * moment to end; a handler that does not return holds the socket, and then this returns at [how]'s limit (for [Shutdown.Immediate] the
 * default one of [Shutdown.Graceful]) with [ShutdownReport.Incomplete]. A plain [close] does not wait: its port may be taken for a moment
 * after it returned. An Apple channel to one peer rides Network.framework, which does not say when the port is free: it is free a moment
 * after this returned.
 */
suspend fun Datagrams.close(how: Shutdown): ShutdownReport =
    when (this) {
        is OwnedChannel -> owned.closeAlone(how)
        // No owner holds it, so its close is one of its own, with the default config's clock.
        else ->
            OwnedUdp(
                ChannelBody(this, ChannelOn.NoChoice),
                LinkNames.next("udp"),
                OnThrow.Cut,
                TransportConfig.Default.clocks.monotonic,
            ).closeAlone(how)
    }

private suspend fun <C : Datagrams> ConnectionScope.holdingChannel(
    channel: C,
    onThrow: OnThrow,
    config: TransportConfig,
    on: ChannelOn,
    wrap: (C, OwnedUdp) -> C,
): Outcome<C, ScopeEnded> {
    val at = LinkNames.next("udp")
    if (channel is DropsWhatIsCut) channel.cut.tellTo(config.watch, at, config.clocks.monotonic)
    val owned = OwnedUdp(ChannelBody(channel, on), at, onThrow, config.clocks.monotonic)
    val held = wrap(channel, owned)
    if (!admitted(owned)) return Outcome.failed(refusal() ?: ScopeEnded(ScopeEnd.ShutdownCalled))
    if (on is ChannelOn.Chosen) {
        on.network.watchOn(
            config.endWork,
            told = { network, vpn -> config.watch.tell(DatagramLayer, Level.Warning) { LinkBesideVpn(BesideWhich(network, vpn), at) } },
        ) { val _ = owned.closeAlone(Shutdown.Immediate) }
    }
    return Outcome.ok(held)
}

/**
 * Opens an addressed UDP channel bound at [at] ([BindTo.Ephemeral]: every address, on a port the system picks) with [config]'s memory, and answers it, or why there is none: [NotBound] or [ScopeEnded] when this owner began to end
 * (nothing was opened). The channel belongs to this owner: it ends with the owner's shutdown, or earlier through [close] with a
 * [Shutdown]. [receiveBufferSize] bounds the staging buffer of each received datagram.
 *
 * ```kotlin given="peer: SocketAddress, payload: ReadBuffer"
 * connectionScope {
 *     val channel = bindUdp(BindTo.loopback(LocalPort.Ephemeral)).orReturn { return@connectionScope println(it) }
 *     channel.send(peer, payload)
 * }
 * ```
 */
suspend fun ConnectionScope.bindUdp(
    at: BindTo = BindTo.Ephemeral,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<AnyPeerDatagramChannel, NotBound> {
    refusal()?.let { return Outcome.failed(it) }
    val open: suspend (NetworkBinding) -> Outcome<AnyPeerDatagramChannel, NotBound> = { binding ->
        try {
            Outcome.ok(UdpSocket.bind(at, receiveBufferSize, config.bufferFactory, binding))
        } catch (e: UdpBindException) {
            Outcome.failed(NotBound(e.at, e.error.asFailure(e.at)))
        } catch (e: TransportException) {
            Outcome.failed(config.notBoundOnNetwork(at, e))
        }
    }
    return when (val taken = config.networkInTime(at.asDialed(), UDP_AROUND_VPN)) {
        NetworkTaken.OfTheSystem ->
            open(NetworkBinding.DefaultRoute).fold(
                { channel ->
                    holdingChannel(channel, onThrow, config, ChannelOn.NoChoice) { c, o -> OwnedAnyPeer(c, o, ChannelOn.NoChoice) }
                },
                { Outcome.failed(it) },
            )
        is NetworkTaken.Refused -> Outcome.failed(NotBound(at, TransportFailure.Listen.NoAllowedNetwork(config.networks, taken.why)))
        is NetworkTaken.On -> onChosen(taken.hold, onThrow, config, open, { it }) { c, o, on -> OwnedAnyPeer(c, o, on) }
    }
}

/** [bindUdp] on this owner, then [block] with the channel as its receiver; the channel ends when [block] ends. */
suspend fun <R> ConnectionScope.bindUdp(
    at: BindTo = BindTo.Ephemeral,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend AnyPeerDatagramChannel.() -> R,
): Outcome<R, NotBound> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return bindUdp(at, receiveBufferSize, config, onThrow).fold(
        { channel -> Outcome.ok((channel as OwnedChannel).owned.runBlock(channel, block)) },
        { Outcome.failed(it) },
    )
}

/** [bindUdp] with an owner of its own for [block]: the channel ends when [block] does. */
suspend fun <R> bindUdp(
    at: BindTo = BindTo.Ephemeral,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend AnyPeerDatagramChannel.() -> R,
): Outcome<R, NotBound> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return connectionScope(config, onThrow) { bindUdp(at, receiveBufferSize, config, onThrow, block) }
}

/** A bind reaches nobody by name: this stands for it where a dial's peer is asked for, with this host itself told apart. */
internal fun BindTo.asDialed(): Dialed {
    val local =
        when (val at = address) {
            is BindAddress.AnyAddress -> IpAddress.V4(0)
            is BindAddress.Loopback -> IpAddress.LoopbackV4
            is BindAddress.At -> at.address
        }
    return Dialed.Target(Dial(Host.Literal(local), ANY_PEER))
}

private val ANY_PEER = Port(1)

internal fun TransportConfig.notBoundOnNetwork(
    at: BindTo,
    e: TransportException,
): NotBound {
    val failure = e.failure
    return NotBound(
        at,
        if (failure is TransportFailure.Connect.NoAllowedNetwork) {
            TransportFailure.Listen.NoAllowedNetwork(
                networks,
                failure.why,
            )
        } else {
            failure
        },
    )
}

/** The channel [open] answers on the network of [hold], which is given back when the channel ends, or now when there is none. */
private suspend fun <C : Datagrams, F : Failure> ConnectionScope.onChosen(
    hold: NetworkHold,
    onThrow: OnThrow,
    config: TransportConfig,
    open: suspend (NetworkBinding) -> Outcome<C, F>,
    ended: (ScopeEnded) -> F,
    wrap: (C, OwnedUdp, ChannelOn) -> C,
): Outcome<C, F> {
    val on = ChannelOn.Chosen(OnNetwork(hold))
    var held = false
    try {
        return open(hold.route.binding).fold(
            { channel ->
                holdingChannel(channel, onThrow, config, on) { c, o -> wrap(c, o, on) }
                    .also { out ->
                        out.fold({ held = true }) { }
                    }.fold({ Outcome.ok(it) }, { Outcome.failed(ended(it)) })
            },
            { Outcome.failed(it) },
        )
    } finally {
        if (!held) on.network.over(LinkFailures.weClosed)
    }
}

/** UDP's own word on a VPN: no channel goes around one unless the app says so. */
private val UDP_AROUND_VPN: AroundVpn = AroundVpn.Never

/**
 * Opens a UDP socket with one fixed peer, [to]: known elsewhere as a connected UDP socket.
 *
 * UDP has no connection. Opening tells the system whom this socket talks to and sends nothing, so a success does not say that anybody
 * listens there, nor that the way there works. From then on `send(payload)` goes to [to], and only what comes from [to] is received. The
 * socket is bound at [from] (the system picks the local end for [BindTo.Ephemeral]). For many peers there is [bindUdp].
 *
 * Answers [NotOpened] when no socket was opened: the system knows no way to [to], does not allow it, or [from] is in use, with the same
 * [TransportFailure] a TCP or QUIC dial answers for it.
 *
 * The name is resolved by [TransportConfig.nameResolution], within [TransportConfig.connectTimeout], and its addresses are tried in order,
 * with a [TransportConfig.dialCheck] each only when the check allows it; a name without an address, or no address allowed, is
 * [NotOpened] too. Only this call is asked about: a send of a channel from [bindUdp] names its own peer and is
 * never checked.
 */
suspend fun ConnectionScope.openUdp(
    to: Dial.HostPort,
    from: BindTo = BindTo.Ephemeral,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<OnePeerDatagramChannel, UdpNotOpened> {
    refusal()?.let { return Outcome.failed(it) }
    val open: suspend (TransportConfig, NetworkBinding) -> Outcome<OnePeerDatagramChannel, UdpNotOpened> = { onIt, binding ->
        try {
            Outcome.ok(connectFirst(to, from, receiveBufferSize, onIt, binding))
        } catch (e: TransportException) {
            Outcome.failed(udpDialEnd(e, Dialed.Target(to)))
        }
    }
    // Before the name is looked up.
    return when (val taken = config.networkInTime(Dialed.Target(to), UDP_AROUND_VPN)) {
        NetworkTaken.OfTheSystem ->
            open(config, NetworkBinding.DefaultRoute).fold(
                { channel ->
                    holdingChannel(channel, onThrow, config, ChannelOn.NoChoice) { c, o -> OwnedOnePeer(c, o, ChannelOn.NoChoice) }
                },
                { Outcome.failed(it) },
            )
        is NetworkTaken.Refused -> {
            val dialed = Dialed.Target(to)
            Outcome.failed(UdpNotOpened(TransportFailure.Connect.NoAllowedNetwork(dialed, taken.why), dialed))
        }
        is NetworkTaken.On ->
            onChosen(taken.hold, onThrow, config, { open(config.on(taken.hold), it) }, { it }) { c, o, on -> OwnedOnePeer(c, o, on) }
    }
}

/** A channel to the first address of [to] that the system opens and [config]'s check, if it has one, allows; each address not allowed is told to the observer. */
private suspend fun connectFirst(
    to: Dial.HostPort,
    from: BindTo,
    receiveBufferSize: ByteCount,
    config: TransportConfig,
    binding: NetworkBinding,
): OnePeerDatagramChannel =
    connectRace(
        candidates = config.endpointsOf(to),
        dialedOf = { Dialed.Endpoint(it, to) },
        // A UDP connect sends nothing, so it has nothing to race.
        pacing = ConnectPacing.Sequential,
        verdict = AttemptVerdict::of,
        close = { it.close() },
    ) { candidate ->
        try {
            config.admitWithin(candidate, to, DialTransport.Datagram)
        } catch (e: TransportException) {
            val refused = e.failure
            if (refused is TransportFailure.Connect.NotAllowed) {
                config.watch.tell(DatagramLayer, Level.Warning) {
                    LinkDialRefused(NotOpened.NotAllowed.DialRefused(refused.dialed, refused.why), LinkNames.next("udp"))
                }
            }
            throw e
        }
        try {
            UdpSocket.connect(Dial(Host.Literal(candidate.ip), candidate.port), from, receiveBufferSize, config.bufferFactory, binding)
        } catch (e: UdpConnectException) {
            throw TransportException(e.error.asFailure(Dialed.Endpoint(candidate, to), from), e)
        }
    }

/** [openUdp] on this owner, then [block] with the channel as its receiver; the channel ends when [block] ends. */
suspend fun <R> ConnectionScope.openUdp(
    to: Dial.HostPort,
    from: BindTo = BindTo.Ephemeral,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend OnePeerDatagramChannel.() -> R,
): Outcome<R, UdpNotOpened> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return openUdp(to, from, receiveBufferSize, config, onThrow).fold(
        { channel -> Outcome.ok((channel as OwnedChannel).owned.runBlock(channel, block)) },
        { Outcome.failed(it) },
    )
}

/** [openUdp] with an owner of its own for [block]: the channel ends when [block] does. */
suspend fun <R> openUdp(
    to: Dial.HostPort,
    from: BindTo = BindTo.Ephemeral,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend OnePeerDatagramChannel.() -> R,
): Outcome<R, UdpNotOpened> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return connectionScope(config, onThrow) {
        openUdp(to, from, receiveBufferSize, config, onThrow, block)
    }
}

/**
 * Opens a multicast-capable UDP channel on the wildcard address of [family] and [port], as [bindUdp] opens an addressed one; join a
 * group with [MulticastDatagramChannel.joinGroup]. Answers [NotBound] when the bind was refused.
 */
suspend fun ConnectionScope.bindUdpMulticast(
    port: Port,
    family: IpFamily = IpFamily.V4,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<MulticastDatagramChannel, NotBound> {
    refusal()?.let { return Outcome.failed(it) }
    config.mayBind(BindTo.anyAddress(port)).fold({ }, { return Outcome.failed(it) })
    val channel =
        try {
            UdpSocket.bindMulticast(LocalPort.At(port), family, receiveBufferSize, config.bufferFactory)
        } catch (e: UdpBindException) {
            return Outcome.failed(NotBound(e.at, e.error.asFailure(e.at)))
        }
    return holdingChannel(channel, onThrow, config, ChannelOn.NoChoice) { c, o -> OwnedMulticast(c, o) }
}

/** [bindUdpMulticast] on this owner, then [block] with the channel as its receiver; the channel ends when [block] ends. */
suspend fun <R> ConnectionScope.bindUdpMulticast(
    port: Port,
    family: IpFamily = IpFamily.V4,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend MulticastDatagramChannel.() -> R,
): Outcome<R, NotBound> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return bindUdpMulticast(port, family, receiveBufferSize, config, onThrow).fold(
        { channel -> Outcome.ok((channel as OwnedChannel).owned.runBlock(channel, block)) },
        { Outcome.failed(it) },
    )
}

/** [bindUdpMulticast] with an owner of its own for [block]: the channel ends when [block] does. */
suspend fun <R> bindUdpMulticast(
    port: Port,
    family: IpFamily = IpFamily.V4,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend MulticastDatagramChannel.() -> R,
): Outcome<R, NotBound> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return connectionScope(config, onThrow) { bindUdpMulticast(port, family, receiveBufferSize, config, onThrow, block) }
}
