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
import com.ditchoom.io.datagram.DatagramLayer
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.LinkDialRefused
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.tell
import com.ditchoom.transport.AttemptVerdict
import com.ditchoom.transport.ConnectPacing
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
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.UdpNotOpened
import com.ditchoom.transport.admitWithin
import com.ditchoom.transport.connectRace
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.ChannelOn
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.OnePeerDatagramChannel
import com.ditchoom.transport.datagram.OwnedAnyPeer
import com.ditchoom.transport.datagram.OwnedChannel
import com.ditchoom.transport.datagram.OwnedOnePeer
import com.ditchoom.transport.datagram.OwnedUdp
import com.ditchoom.transport.datagram.close
import com.ditchoom.transport.datagram.holdingChannel
import com.ditchoom.transport.datagram.runBlock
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
