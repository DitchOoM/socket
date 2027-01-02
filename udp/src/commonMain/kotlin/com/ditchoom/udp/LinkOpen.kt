@file:MustUseReturnValues
@file:OptIn(ExperimentalSansIoApi::class, ExperimentalContracts::class, ProtocolAuthor::class, InternalOutcomeApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.IoDsl
import com.ditchoom.io.datagram.DatagramInbox
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramSlots
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.kind
import com.ditchoom.io.datagram.receive
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.RefusedDial
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.mayBind
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

// A datagram link on an owner (`ConnectionScope`): `openDatagramLink`, in three forms. The plain form answers the link, which ends with
// the owner (or at once through its own `close(how)`); the block form on the owner runs a block on it and ends it with the block; the
// block form with no owner makes one for the block. There is no plain form without an owner: it would be open for ever. The config
// gives the observer, the recording, the memory (`bufferFactory`) and the clocks; the link's name (`udp#3`) is made at open.

/** Which peers a link talks to. */
internal sealed interface LinkPeer {
    /** Any peer: each send names its target, each receive names its sender. */
    data object Any : LinkPeer

    /** One [peer]: the kernel filters to it and reports its ICMP errors. */
    class One(
        val peer: PeerKey,
    ) : LinkPeer
}

/** Why a link was not opened: this platform has no datagram engine to open one with (Apple and the browser run `UdpSocket` over the platform's own API). */
internal class NoDatagramEngine : Failure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/NoDatagramEngine"
}

/** Why a link was not opened: the engine refused for [refusal]. */
internal class LinkNotOpened(
    val refusal: DatagramRefusal,
) : RefusedDial {
    override val kind: FailureKind get() = refusal.kind

    override fun toString(): String = "Failure/LinkNotOpened($refusal)"
}

/** Why a link's close or flush failed: the socket refused for [refusal]. */
internal class LinkRefused(
    val refusal: DatagramRefusal,
) : Failure {
    override val kind: FailureKind get() = refusal.kind

    override fun toString(): String = "Failure/LinkRefused($refusal)"
}

/** What [DatagramLinkHandle.queue] did. */
internal enum class Queued {
    /** The datagram is in the link's queue. */
    Taken,

    /** The queue has no room (or the datagram is empty or larger than a slot): nothing was queued. */
    Full,

    /** The link ended, or is ending: nothing is queued. */
    Closed,
}

private val closedSend: SendResult = SendResult.Refused(DatagramRefusal.LinkRefusal.Closed)
private val closedReceive: ReceiveResult = ReceiveResult.Refused(DatagramRefusal.LinkRefusal.Closed)

/**
 * One datagram link as its owner holds it. The app queues datagrams ([queue]), sends what the system takes ([flush]) and receives
 * ([receive]) from the loop's thread, one call at a time, the way a [DatagramLink] is driven; the owner ends it with its own end
 * (graceful: what is queued is sent first; immediate: it is dropped and counted per peer in a [LinkUnfinished]).
 *
 * Every call allocates nothing. A call after the end answers [Queued.Closed] or a refusal of [DatagramRefusal.LinkRefusal.Closed].
 */
internal class DatagramLinkHandle internal constructor(
    /** What the link's facts are named by (`udp#3`). */
    val at: Where.Link,
    /** The local end the socket is bound to (the port the system chose, when 0 was asked). */
    val local: PeerKey,
    /** What the system gave for the buffer sizes asked. */
    val granted: GrantedSocketBuffers,
    /** The link: what a loop waits on ([DatagramLink.waits]) and its capabilities. Do not [DatagramLink.close] it: end the handle. */
    val link: DatagramLink,
    /** What [receive] filled: read each slot after it. */
    val inbox: DatagramInbox,
    private val outbox: DatagramOutbox,
    internal val owned: OwnedUdp,
) {
    /** Queues [payload] for [to] (a copy of its readable window: the cursor stays), to leave [from] ([PeerKey.Unknown] where the kernel chooses). */
    fun queue(
        to: PeerKey,
        payload: ReadBuffer,
        from: PeerKey = PeerKey.Unknown,
    ): Queued {
        if (!owned.enter()) return Queued.Closed
        val start = payload.position()
        try {
            return when (outbox.put(to, from, payload)) {
                Put.Taken -> Queued.Taken
                else -> Queued.Full
            }
        } finally {
            // A datagram send reads its payload without consuming it (the contract of every send in this module).
            payload.position(start)
            owned.exit()
        }
    }

    /** Sends what the system takes now of what is queued, in order; what it does not take stays queued. */
    fun flush(): SendResult {
        if (!owned.enter()) return closedSend
        try {
            val result = link.send(outbox)
            if (result is SendResult.Took) {
                outbox.consume(result.count)
                if (result.count > 0) owned.sent()
            }
            return result
        } finally {
            owned.exit()
        }
    }

    /** Receives what waits into [inbox]. */
    fun receive(): ReceiveResult {
        if (!owned.enter()) return closedReceive
        try {
            return link.receive(inbox)
        } finally {
            owned.exit()
        }
    }

    /** How many datagrams are queued now. */
    val queuedCount: Int get() = outbox.count

    /**
     * Ends this link on its own, [how], and answers its report: [ShutdownReport.Clean.Confirmed] for a link that sent nothing, [ShutdownReport.Clean.HandedOver] once
     * a datagram went to the system (nobody sees it arrive), or what it left queued as a [LinkUnfinished].
     * [Shutdown.Graceful] sends what is queued first, within its limit; what is left at the limit ends as with [Shutdown.Immediate].
     * The link leaves its owner. Safe to call twice.
     */
    suspend fun close(how: Shutdown = Shutdown.Graceful()): ShutdownReport = owned.closeAlone(how)
}

/** What a link is, to its owner: the queue is the outbox, the sockets are the link's. */
internal class LinkBody(
    private val link: DatagramLink,
    private val outbox: DatagramOutbox,
    private val inbox: DatagramInbox,
) : UdpBody {
    override fun flushQueued(): Flush {
        if (outbox.count == 0) return Flush.Drained
        return when (val sent = link.send(outbox)) {
            is SendResult.Took -> {
                outbox.consume(sent.count)
                if (outbox.count == 0) Flush.Drained else Flush.Waiting
            }
            is SendResult.Refused -> Flush.Stuck(LinkRefused(sent.refusal))
        }
    }

    override fun queuedNow(): List<PeerNotSent> {
        if (outbox.count == 0) return emptyList()
        val byPeer = LinkedHashMap<PeerKey, Int>()
        for (i in 0 until outbox.count) {
            val peer = outbox.target(i)
            byPeer[peer] = (byPeer[peer] ?: 0) + 1
        }
        return byPeer.map { (peer, count) -> PeerNotSent(peer, count) }
    }

    override fun discardQueued() = outbox.clear()

    override fun closeSockets(): Failure? {
        val failure: Failure? =
            try {
                when (val closed = link.close()) {
                    LinkClosed.Closed -> null
                    is LinkClosed.Failed -> LinkRefused(closed.refusal)
                }
            } catch (t: Throwable) {
                End.Threw(t)
            }
        outbox.free()
        inbox.free()
        return failure
    }
}

/**
 * Opens a datagram link bound at [at] (an ephemeral port: read [DatagramLinkHandle.local]) talking to [peer], with
 * [config]'s memory, clocks and observer, and answers it, or why there is none: [NoDatagramEngine], [LinkNotOpened] (the system refused:
 * address in use, not permitted, no descriptor), or [ScopeEnded] when this owner began to end (nothing was opened). The link belongs to
 * this owner: it ends with the owner's shutdown, or earlier through [DatagramLinkHandle.close], and an owner that ends several links
 * ends each on its own: one link's throw or failure never ends another. [onThrow] is what a throw out of the link's block does.
 *
 * ```kotlin skip="for the author of a protocol"
 * connectionScope {
 *     val link = openDatagramLink(BindTo.loopback(LocalPort.Ephemeral)).orReturn { return@connectionScope println(it) }
 *     link.queue(peer, payload)
 *     link.flush()
 * }
 * ```
 */
internal suspend fun ConnectionScope.openDatagramLink(
    at: BindTo,
    peer: LinkPeer = LinkPeer.Any,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<DatagramLinkHandle, Failure> = openDatagramLinkOn(linkEngine(config.bufferFactory), at, peer, config, onThrow)

/**
 * [openDatagramLink] on this owner, then [block] with the link as its receiver. When [block] ends the link ends: gracefully after a
 * return or a cancel (what is queued is sent first), and as [onThrow] says after a throw, which goes on to the caller. The failure is
 * only the open's; [block] did not run then.
 */
internal suspend fun <R> ConnectionScope.openDatagramLink(
    at: BindTo,
    peer: LinkPeer = LinkPeer.Any,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend DatagramLinkHandle.() -> R,
): Outcome<R, Failure> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return openDatagramLink(
        at,
        peer,
        config,
        onThrow,
    ).fold({ link -> Outcome.ok(link.owned.runBlock(link, block)) }, { Outcome.failed(it) })
}

/** [openDatagramLink] with an owner of its own for [block]: the link ends when [block] does. */
internal suspend fun <R> openDatagramLink(
    at: BindTo,
    peer: LinkPeer = LinkPeer.Any,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend DatagramLinkHandle.() -> R,
): Outcome<R, Failure> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return connectionScope(config, onThrow) { openDatagramLink(at, peer, config, onThrow, block) }
}

/** [openDatagramLink] over [engine] (null: this platform has none). The seam the tests open virtual links through. */
internal suspend fun ConnectionScope.openDatagramLinkOn(
    engine: DatagramEngine?,
    at: BindTo,
    peer: LinkPeer,
    config: TransportConfig,
    onThrow: OnThrow,
    slots: DatagramSlots = DatagramSlots.Standard,
): Outcome<DatagramLinkHandle, Failure> {
    // Before anything is opened: no socket, no memory.
    refusal()?.let { return Outcome.failed(it) }
    config.mayBind(at).fold({ }, { return Outcome.failed(it) })
    if (engine == null) return Outcome.failed(NoDatagramEngine())
    val linkName = LinkNames.next("udp")
    val peering =
        when (peer) {
            LinkPeer.Any -> Peering.AnyPeer
            is LinkPeer.One -> Peering.OnePeer(peer.peer)
        }
    val bind =
        when (val asked = at.toLinkBind()) {
            is BindAsked.At -> asked.bind
            BindAsked.NoSuchInterface -> return Outcome.failed(LinkNotOpened(DatagramRefusal.Address.Unavailable))
        }
    val spec =
        LinkSpec
            .of(bind, NetworkBinding.DefaultRoute)
            .withPeering(peering)
            .withWatch(config.watch)
            .withAt(linkName)
    // Before the socket: a later send's failure is mapped with what this makes, and mapping must load nothing.
    prepareLinkOpen()
    val opened =
        when (val made = engine.open(spec)) {
            is Opened.Refused -> return Outcome.failed(LinkNotOpened(made.refusal))
            is Opened.Link -> made
        }
    val factory: BufferFactory = config.bufferFactory
    val inbox = DatagramInbox(factory, slots.count, slots.bytes.inWholeBytes.toInt())
    val outbox = DatagramOutbox(opened.link, factory, slots.count, slots.bytes.inWholeBytes.toInt())
    val owned = OwnedUdp(LinkBody(opened.link, outbox, inbox), linkName, onThrow, config.clocks.monotonic)
    // The owner may have begun to end while the socket opened: it ends the fresh link at once (nothing waits for it) and the open says so.
    if (!admitted(owned)) return Outcome.failed(refusal() ?: ScopeEnded(ScopeEnd.ShutdownCalled))
    return Outcome.ok(DatagramLinkHandle(linkName, opened.local, opened.granted, opened.link, inbox, outbox, owned))
}

/** What opens this platform's links, or null where there is none. */
private fun linkEngine(factory: BufferFactory): DatagramEngine? =
    when (val found = DatagramEngines.ofThisHost(factory)) {
        is EngineFound.Ready -> found.engine
        is EngineFound.Unavailable -> null
    }

/**
 * What this platform makes before it opens a link, so that mapping a later failure opens and loads nothing; never on the caller's
 * thread. Nothing where a failure carries its number.
 */
internal expect suspend fun prepareLinkOpen()
