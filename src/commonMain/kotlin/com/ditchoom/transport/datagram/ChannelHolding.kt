@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:MustUseReturnValues
@file:OptIn(
    ExperimentalDatagramApi::class,
    ExperimentalSansIoApi::class,
    ExperimentalContracts::class,
    ProtocolAuthor::class,
    ExperimentalIoApi::class,
)

package com.ditchoom.transport.datagram

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLayer
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.LinkBesideVpn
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
import com.ditchoom.transport.ConnectionNetwork
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnNetwork
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.VpnSeen
import com.ditchoom.transport.on
import kotlin.contracts.ExperimentalContracts

// A channel on an owner, as `openUdp` and `openDatagrams` hold it: one ownership (`OwnedUdp`), and a close that reports.

/** A channel its owner holds: what [close] with a [Shutdown] finds. */
@InternalSocketApi
interface OwnedChannel {
    val owned: OwnedUdp
}

/** What a channel is, to its owner: no queue (its send never waits: the system took it or it was dropped), one socket. */
@InternalSocketApi
class ChannelBody(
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
@InternalSocketApi
sealed interface ChannelOn {
    /** None: the system routes it. */
    data object NoChoice : ChannelOn

    class Chosen(
        val network: OnNetwork,
    ) : ChannelOn
}

/** The network a channel goes on over, and what came up beside it. */
@InternalSocketApi
class BesideWhich(
    private val network: ConnectionNetwork,
    private val vpn: VpnSeen,
) : Described {
    override fun describe(out: FactWriter) {
        out.put("network", Shown(network.toString()))
        out.put("vpn", Shown(vpn.name))
    }
}

/** What [step] came to, told as the loss of the network when the channel ended for that. */
@InternalSocketApi
fun ChannelOn.told(step: ReceiveStep): ReceiveStep =
    if (this is ChannelOn.Chosen && step is DatagramReceipt.Closed) DatagramReceipt.Closed(network.lostOr(step.end)) else step

@InternalSocketApi
class OwnedAnyPeer(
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

@InternalSocketApi
class OwnedOnePeer(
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

/**
 * Ends this channel on its own, [how], and answers its report: [ShutdownReport.Clean.Confirmed] for a channel that sent nothing and
 * [ShutdownReport.Clean.HandedOver] of one once it sent a datagram (nobody sees a datagram arrive), unless something queued on a link was
 * left, the close itself failed, or the socket was still held at the limit. The channel leaves its owner. Safe to call twice.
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

@InternalSocketApi
suspend fun <C : Datagrams> ConnectionScope.holdingChannel(
    channel: C,
    onThrow: OnThrow,
    config: TransportConfig,
    on: ChannelOn,
    name: String = "udp",
    body: (C) -> UdpBody = { ChannelBody(it, on) },
    wrap: (C, OwnedUdp) -> C,
): Outcome<C, ScopeEnded> {
    val at = LinkNames.next(name)
    if (channel is DropsWhatIsCut) channel.cut.tellTo(config.watch, at, config.clocks.monotonic)
    val owned = OwnedUdp(body(channel), at, onThrow, config.clocks.monotonic)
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
