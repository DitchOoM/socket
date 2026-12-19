@file:MustUseReturnValues
@file:OptIn(
    InternalSocketApi::class,
    InternalIoApi::class,
    ExperimentalDatagramApi::class,
    ExperimentalSansIoApi::class,
    ExperimentalContracts::class,
)

package com.ditchoom.udp

import com.ditchoom.address.IpFamily
import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Unavailable
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.shutdownReportOf
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort

// UDP channels on an owner (`ConnectionScope`): `bindUdp`, `connectUdp` and `bindUdpMulticast`, each in three forms, as `connectTcp`
// and `openDatagramLink` have. The plain form answers the channel, which ends with the owner (or at once through `close(how)`); the
// block form on the owner runs a block on it and ends it with the block; the block form with no owner makes one for the block. The
// ownership is the link's (`OwnedUdp`): a channel's send suspends until the system took the datagram, so it queues nothing and its
// report is always clean. The channel's memory comes from `config.bufferFactory`.

/** Why a bind was refused, as the sealed [error] says ([UdpBindError.AddressInUse] and the rest). */
class UdpNotBound(
    val host: String,
    val port: Int,
    val error: UdpBindError,
) : Unavailable {
    override fun toString(): String = "Failure/Unavailable/UdpNotBound($host:$port, ${error.describe()})"
}

/** Why a connect was refused, as the sealed [error] says. */
class UdpNotConnected(
    val error: UdpConnectError,
) : Unavailable {
    override fun toString(): String = "Failure/Unavailable/UdpNotConnected(${error.describe()})"
}

/** A channel its owner holds: what [close] with a [Shutdown] finds. */
internal interface OwnedChannel {
    val owned: OwnedUdp
}

/** What a channel is, to its owner: no queue (its send suspends until the system took it), one socket. */
private class ChannelBody(
    private val channel: DatagramChannel,
) : UdpBody {
    override fun flushQueued(): Flush = Flush.Drained

    override fun queuedNow(): List<PeerNotSent> = emptyList()

    override fun discardQueued() = Unit

    override fun closeSockets(): Failure? =
        try {
            channel.close()
            null
        } catch (t: Throwable) {
            End.Threw(t)
        }
}

private class OwnedAddressed(
    private val inner: AddressedDatagramChannel,
    override val owned: OwnedUdp,
) : AddressedDatagramChannel by inner,
    OwnedChannel {
    override fun close() {
        owned.closeNow()
    }
}

private class OwnedConnected(
    private val inner: ConnectedDatagramChannel,
    override val owned: OwnedUdp,
) : ConnectedDatagramChannel by inner,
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
 * unless the close itself failed. The channel leaves its owner. Safe to call twice. On a channel no owner holds it is [close].
 */
suspend fun DatagramChannel.close(how: Shutdown): ShutdownReport {
    val owned = (this as? OwnedChannel)?.owned
    if (owned != null) return owned.closeAlone(how)
    close()
    return shutdownReportOf(emptyList())
}

private suspend fun <C : DatagramChannel> ConnectionScope.holdingChannel(
    channel: C,
    onThrow: OnThrow,
    config: TransportConfig,
    wrap: (C, OwnedUdp) -> C,
): Outcome<C> {
    val owned = OwnedUdp(ChannelBody(channel), LinkNames.next("udp"), onThrow, config.clocks.monotonic)
    val held = wrap(channel, owned)
    if (!admitted(owned)) return Outcome.failed(refusal() ?: ScopeEnded(ScopeEnd.ShutdownCalled))
    return Outcome.ok(held)
}

/**
 * Opens an addressed UDP channel bound to [localHost]:[localPort] (every address when [localHost] is null; port 0 takes an ephemeral
 * port) with [config]'s memory, and answers it, or why there is none: [UdpNotBound] or [ScopeEnded] when this owner began to end
 * (nothing was opened). The channel belongs to this owner: it ends with the owner's shutdown, or earlier through [close] with a
 * [Shutdown]. [receiveBufferSize] bounds the staging buffer of each received datagram.
 *
 * ```
 * connectionScope {
 *     val channel = bindUdp(BindTo.loopback(LocalPort.Ephemeral)).orReturn { return it }
 *     channel.send(payload, to = peer)
 * }
 * ```
 */
suspend fun ConnectionScope.bindUdp(
    localHost: String? = null,
    localPort: Int = 0,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<AddressedDatagramChannel> {
    refusal()?.let { return Outcome.failed(it) }
    val channel =
        try {
            UdpSocket.bind(localHost, localPort, receiveBufferSize, config.bufferFactory)
        } catch (e: UdpBindException) {
            return Outcome.failed(UdpNotBound(e.host, e.port, e.error))
        }
    return holdingChannel(channel, onThrow, config) { c, o -> OwnedAddressed(c, o) }
}

/** [bindUdp] on this owner, then [block] with the channel as its receiver; the channel ends when [block] ends. */
suspend fun <R> ConnectionScope.bindUdp(
    localHost: String? = null,
    localPort: Int = 0,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend AddressedDatagramChannel.() -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return bindUdp(BindTo.at(IpAddress(localHost), localPort), receiveBufferSize = receiveBufferSize, config = config, onThrow = onThrow).fold(
        { channel -> Outcome.ok((channel as OwnedChannel).owned.runBlock(channel, block)) },
        { Outcome.failed(it) },
    )
}

/** [bindUdp] with an owner of its own for [block]: the channel ends when [block] does. */
suspend fun <R> bindUdp(
    localHost: String? = null,
    localPort: Int = 0,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend AddressedDatagramChannel.() -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return connectionScope(config, onThrow) { bindUdp(BindTo.at(IpAddress(localHost), localPort), receiveBufferSize = receiveBufferSize, config = config, onThrow = onThrow, block) }
}

/**
 * Opens a connected UDP channel to [remoteHost]:[remotePort], bound to [localHost]:[localPort], as [bindUdp] opens an addressed one:
 * `send(payload)` targets the fixed peer. Answers [UdpNotConnected] when the connect was refused.
 */
suspend fun ConnectionScope.connectUdp(
    remoteHost: String,
    remotePort: Int,
    localHost: String? = null,
    localPort: Int = 0,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<ConnectedDatagramChannel> {
    refusal()?.let { return Outcome.failed(it) }
    val channel =
        try {
            UdpSocket.connect(remoteHost, remotePort, localHost, localPort, receiveBufferSize, config.bufferFactory)
        } catch (e: UdpConnectException) {
            return Outcome.failed(UdpNotConnected(e.error))
        }
    return holdingChannel(channel, onThrow, config) { c, o -> OwnedConnected(c, o) }
}

/** [connectUdp] on this owner, then [block] with the channel as its receiver; the channel ends when [block] ends. */
suspend fun <R> ConnectionScope.connectUdp(
    remoteHost: String,
    remotePort: Int,
    localHost: String? = null,
    localPort: Int = 0,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend ConnectedDatagramChannel.() -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return connectUdp(Dial(remoteHost, remotePort), from = BindTo.at(IpAddress(localHost), localPort), receiveBufferSize = receiveBufferSize, config = config, onThrow = onThrow).fold(
        { channel -> Outcome.ok((channel as OwnedChannel).owned.runBlock(channel, block)) },
        { Outcome.failed(it) },
    )
}

/** [connectUdp] with an owner of its own for [block]: the channel ends when [block] does. */
suspend fun <R> connectUdp(
    remoteHost: String,
    remotePort: Int,
    localHost: String? = null,
    localPort: Int = 0,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend ConnectedDatagramChannel.() -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return connectionScope(config, onThrow) {
        connectUdp(Dial(remoteHost, remotePort), from = BindTo.at(IpAddress(localHost), localPort), receiveBufferSize = receiveBufferSize, config = config, onThrow = onThrow, block)
    }
}

/**
 * Opens a multicast-capable UDP channel on the wildcard address of [family] and [port], as [bindUdp] opens an addressed one; join a
 * group with [MulticastDatagramChannel.joinGroup]. Answers [UdpNotBound] when the bind was refused.
 */
suspend fun ConnectionScope.bindUdpMulticast(
    port: Int,
    family: IpFamily = IpFamily.V4,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<MulticastDatagramChannel> {
    refusal()?.let { return Outcome.failed(it) }
    val channel =
        try {
            UdpSocket.bindMulticast(port, family, receiveBufferSize, config.bufferFactory)
        } catch (e: UdpBindException) {
            return Outcome.failed(UdpNotBound(e.host, e.port, e.error))
        }
    return holdingChannel(channel, onThrow, config) { c, o -> OwnedMulticast(c, o) }
}

/** [bindUdpMulticast] on this owner, then [block] with the channel as its receiver; the channel ends when [block] ends. */
suspend fun <R> ConnectionScope.bindUdpMulticast(
    port: Int,
    family: IpFamily = IpFamily.V4,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend MulticastDatagramChannel.() -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return bindUdpMulticast(port, family, receiveBufferSize = receiveBufferSize, config = config, onThrow = onThrow).fold(
        { channel -> Outcome.ok((channel as OwnedChannel).owned.runBlock(channel, block)) },
        { Outcome.failed(it) },
    )
}

/** [bindUdpMulticast] with an owner of its own for [block]: the channel ends when [block] does. */
suspend fun <R> bindUdpMulticast(
    port: Int,
    family: IpFamily = IpFamily.V4,
    receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend MulticastDatagramChannel.() -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return connectionScope(config, onThrow) { bindUdpMulticast(port, family, receiveBufferSize = receiveBufferSize, config = config, onThrow = onThrow, block) }
}
