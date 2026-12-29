@file:MustUseReturnValues
@file:OptIn(
    InternalSocketApi::class,
    InternalIoApi::class,
    ExperimentalDatagramApi::class,
    ExperimentalSansIoApi::class,
    ExperimentalContracts::class,
    ProtocolAuthor::class,
    InternalOutcomeApi::class,
)

package com.ditchoom.udp

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.io.datagram.DatagramLayer
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.LinkDialRefused
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.RefusedDial
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.tell
import com.ditchoom.transport.AttemptVerdict
import com.ditchoom.transport.ConnectPacing
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.DialTransport
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.NetworksHere
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.RouteAnswer
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.admitWithin
import com.ditchoom.transport.connectRace
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.dialEnd
import com.ditchoom.transport.endpointsOf
import com.ditchoom.transport.mayBind
import com.ditchoom.transport.routeAmong
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

// UDP channels on an owner (`ConnectionScope`): `bindUdp`, `connectUdp` and `bindUdpMulticast`, each in three forms, as `connectTcp`
// and `openDatagramLink` have. The plain form answers the channel, which ends with the owner (or at once through `close(how)`); the
// block form on the owner runs a block on it and ends it with the block; the block form with no owner makes one for the block. The
// ownership is the link's (`OwnedUdp`): a channel's send suspends until the system took the datagram, so it queues nothing and its
// report is always clean. The channel's memory comes from `config.bufferFactory`.

/** Why a bind was refused, as the sealed [error] says ([UdpBindError.AddressInUse] and the rest). */
class UdpNotBound(
    val at: BindTo,
    val error: UdpBindError,
) : Failure {
    override val kind: FailureKind get() = error.kind

    override fun toString(): String = "Failure/UdpNotBound($at, ${error.describe()})"
}

/** Why a connect was refused, as the sealed [error] says. */
class UdpNotConnected internal constructor(
    val error: UdpConnectError,
    override val kind: FailureKind,
) : RefusedDial {
    constructor(error: UdpConnectError) : this(error, error.kind)

    override fun toString(): String = "Failure/UdpNotConnected(${error.describe()})"
}

/** A channel its owner holds: what [close] with a [Shutdown] finds. */
internal interface OwnedChannel {
    val owned: OwnedUdp
}

/** What a channel is, to its owner: no queue (its send never waits: the system took it or it was dropped), one socket. */
private class ChannelBody(
    private val channel: Datagrams,
) : UdpBody {
    override fun flushQueued(): Flush = Flush.Drained

    override fun queuedNow(): List<PeerNotSent> = emptyList()

    override fun discardQueued() = Unit

    override fun closeSockets(): Failure? =
        try {
            channel.close()
            if (channel is DropsWhatIsCut) channel.cut.tellRest()
            null
        } catch (t: Throwable) {
            End.Threw(t)
        }

    private val gone = if (channel is TellsWhenGone) channel.gone else SocketGone().apply { tell() }

    override val isGone: Boolean get() = gone.isGone

    override suspend fun awaitGone() = gone.await()
}

private class OwnedAnyPeer(
    private val inner: AnyPeerDatagramChannel,
    override val owned: OwnedUdp,
) : AnyPeerDatagramChannel by inner,
    OwnedChannel {
    override fun close() {
        owned.closeNow()
    }
}

private class OwnedOnePeer(
    private val inner: OnePeerDatagramChannel,
    override val owned: OwnedUdp,
) : OnePeerDatagramChannel by inner,
    OwnedChannel {
    override fun close() {
        owned.closeNow()
    }
}

private class OwnedMulticast(
    private val inner: MulticastDatagramChannel,
    override val owned: OwnedUdp,
) : MulticastDatagramChannel by inner,
    OwnedChannel {
    override fun close() {
        owned.closeNow()
    }
}

/**
 * Ends this channel on its own, [how], and answers its report: always [ShutdownReport.Clean] for a channel (its sends are not queued)
 * unless the close itself failed, or the socket was still held at the limit. The channel leaves its owner. Safe to call twice.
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
        else -> OwnedUdp(ChannelBody(this), LinkNames.next("udp"), OnThrow.Cut, TransportConfig.Default.clocks.monotonic).closeAlone(how)
    }

private suspend fun <C : Datagrams> ConnectionScope.holdingChannel(
    channel: C,
    onThrow: OnThrow,
    config: TransportConfig,
    wrap: (C, OwnedUdp) -> C,
): Outcome<C> {
    val at = LinkNames.next("udp")
    if (channel is DropsWhatIsCut) channel.cut.tellTo(config.watch, at, config.clocks.monotonic)
    val owned = OwnedUdp(ChannelBody(channel), at, onThrow, config.clocks.monotonic)
    val held = wrap(channel, owned)
    if (!admitted(owned)) return Outcome.failed(refusal() ?: ScopeEnded(ScopeEnd.ShutdownCalled))
    return Outcome.ok(held)
}

/**
 * Opens an addressed UDP channel bound at [at] ([BindTo.Ephemeral]: every address, on a port the system picks) with [config]'s memory, and answers it, or why there is none: [UdpNotBound] or [ScopeEnded] when this owner began to end
 * (nothing was opened). The channel belongs to this owner: it ends with the owner's shutdown, or earlier through [close] with a
 * [Shutdown]. [receiveBufferSize] bounds the staging buffer of each received datagram.
 *
 * ```
 * connectionScope {
 *     val channel = bindUdp(BindTo.loopback(LocalPort.Ephemeral)).orReturn { return it }
 *     channel.send(peer, payload)
 * }
 * ```
 */
suspend fun ConnectionScope.bindUdp(
    at: BindTo = BindTo.Ephemeral,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<AnyPeerDatagramChannel> {
    refusal()?.let { return Outcome.failed(it) }
    config.mayBind(at).fold({ }, { return Outcome.failed(it) })
    val channel =
        try {
            UdpSocket.bind(at, receiveBufferSize, config.bufferFactory)
        } catch (e: UdpBindException) {
            return Outcome.failed(UdpNotBound(e.at, e.error))
        }
    return holdingChannel(channel, onThrow, config) { c, o -> OwnedAnyPeer(c, o) }
}

/** [bindUdp] on this owner, then [block] with the channel as its receiver; the channel ends when [block] ends. */
suspend fun <R> ConnectionScope.bindUdp(
    at: BindTo = BindTo.Ephemeral,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend AnyPeerDatagramChannel.() -> R,
): Outcome<R> {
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
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return connectionScope(config, onThrow) { bindUdp(at, receiveBufferSize, config, onThrow, block) }
}

/** UDP's own word on a VPN: no channel goes around one unless the app says so. */
private val UDP_AROUND_VPN: AroundVpn = AroundVpn.Never

/**
 * Opens a connected UDP channel to [to], bound at [from] (the kernel picks the local end for [BindTo.Ephemeral]), as [bindUdp] opens an addressed one:
 * `send(payload)` targets the fixed peer. Answers [UdpNotConnected] when the connect was refused.
 *
 * The name is resolved by [TransportConfig.nameResolution], within [TransportConfig.connectTimeout], and its addresses are tried in order,
 * with a [TransportConfig.dialCheck] each only when the check allows it; a name without an address, or no address allowed, is
 * [com.ditchoom.transport.Unreachable]. Only this connect is asked about: a send of a channel from [bindUdp] names its own peer and is
 * never checked.
 */
suspend fun ConnectionScope.connectUdp(
    to: Dial.HostPort,
    from: BindTo = BindTo.Ephemeral,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<OnePeerDatagramChannel> {
    refusal()?.let { return Outcome.failed(it) }
    // Before the name is looked up. No UDP channel of the system can be put on a chosen network yet, so every route but the system's own is refused.
    when (val answer = config.networks.routeAmong(Dialed.Target(to), config.aroundVpnOr(UDP_AROUND_VPN)) { NetworksHere.CannotChoose }) {
        is RouteAnswer.Refused -> return Outcome.failed(Unreachable(answer.failure, answer.failure.dialed))
        is RouteAnswer.By -> Unit
    }
    val channel =
        try {
            connectFirst(to, from, receiveBufferSize, config)
        } catch (e: UdpConnectException) {
            return Outcome.failed(UdpNotConnected(e.error, e.error.kindFrom(from)))
        } catch (e: TransportException) {
            return Outcome.failed(dialEnd(e, Dialed.Target(to)))
        }
    return holdingChannel(channel, onThrow, config) { c, o -> OwnedOnePeer(c, o) }
}

/** A channel to the first address of [to] that the system connects and [config]'s check, if it has one, allows; each address not allowed is told to the observer. */
private suspend fun connectFirst(
    to: Dial.HostPort,
    from: BindTo,
    receiveBufferSize: ByteCount,
    config: TransportConfig,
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
                    LinkDialRefused(Unreachable(refused, refused.dialed), LinkNames.next("udp"))
                }
            }
            throw e
        }
        UdpSocket.connect(Dial(Host.Literal(candidate.ip), candidate.port), from, receiveBufferSize, config.bufferFactory)
    }

/** [connectUdp] on this owner, then [block] with the channel as its receiver; the channel ends when [block] ends. */
suspend fun <R> ConnectionScope.connectUdp(
    to: Dial.HostPort,
    from: BindTo = BindTo.Ephemeral,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend OnePeerDatagramChannel.() -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return connectUdp(to, from, receiveBufferSize, config, onThrow).fold(
        { channel -> Outcome.ok((channel as OwnedChannel).owned.runBlock(channel, block)) },
        { Outcome.failed(it) },
    )
}

/** [connectUdp] with an owner of its own for [block]: the channel ends when [block] does. */
suspend fun <R> connectUdp(
    to: Dial.HostPort,
    from: BindTo = BindTo.Ephemeral,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend OnePeerDatagramChannel.() -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return connectionScope(config, onThrow) {
        connectUdp(to, from, receiveBufferSize, config, onThrow, block)
    }
}

/**
 * Opens a multicast-capable UDP channel on the wildcard address of [family] and [port], as [bindUdp] opens an addressed one; join a
 * group with [MulticastDatagramChannel.joinGroup]. Answers [UdpNotBound] when the bind was refused.
 */
suspend fun ConnectionScope.bindUdpMulticast(
    port: Port,
    family: IpFamily = IpFamily.V4,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<MulticastDatagramChannel> {
    refusal()?.let { return Outcome.failed(it) }
    config.mayBind(BindTo.anyAddress(port)).fold({ }, { return Outcome.failed(it) })
    val channel =
        try {
            UdpSocket.bindMulticast(LocalPort.At(port), family, receiveBufferSize, config.bufferFactory)
        } catch (e: UdpBindException) {
            return Outcome.failed(UdpNotBound(e.at, e.error))
        }
    return holdingChannel(channel, onThrow, config) { c, o -> OwnedMulticast(c, o) }
}

/** [bindUdpMulticast] on this owner, then [block] with the channel as its receiver; the channel ends when [block] ends. */
suspend fun <R> ConnectionScope.bindUdpMulticast(
    port: Port,
    family: IpFamily = IpFamily.V4,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend MulticastDatagramChannel.() -> R,
): Outcome<R> {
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
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return connectionScope(config, onThrow) { bindUdpMulticast(port, family, receiveBufferSize, config, onThrow, block) }
}
