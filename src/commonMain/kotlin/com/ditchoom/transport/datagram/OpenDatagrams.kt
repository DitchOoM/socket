@file:MustUseReturnValues
@file:OptIn(
    ExperimentalIoApi::class,
    ExperimentalSansIoApi::class,
    ExperimentalContracts::class,
    ExperimentalDatagramApi::class,
    ProtocolAuthor::class,
)

package com.ditchoom.transport.datagram

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.io.datagram.DatagramInbox
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.DatagramSlots
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

// A packet channel over a link of one's own (`openDatagrams(over = link)`), in the three forms of `openUdp`: on an owner, on an owner with a
// block, and with an owner of its own for a block. The channel is held as `openUdp`'s is (one `OwnedUdp`: the owner's end, the
// close with a report, the observer, the recording and the clocks of the config), by the same code.

/** Why `openDatagrams` opened nothing. */
sealed interface DatagramsNotOpened : Failure {
    /**
     * The link waits on something this call cannot serve: it gives [waits]. A link without a loop of ours is served when it
     * wakes us itself ([LinkWaits.Callbacks]); one that waits on a descriptor, a channel or a ring needs the loop of the module that
     * opened that kind of link (`:udp`).
     */
    @Value
    class WaitNotServed(
        val waits: LinkWaits,
    ) : DatagramsNotOpened {
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun toString(): String = "Failure/DatagramsNotOpened/WaitNotServed(${waits::class.simpleName})"
    }

    /** The owner began to end: nothing was opened, and the link is not closed (it is the caller's). */
    @Value
    class OwnerEnded(
        val ended: ScopeEnded,
    ) : DatagramsNotOpened {
        override val kind: FailureKind get() = ended.kind

        override fun toString(): String = "Failure/DatagramsNotOpened/OwnerEnded($ended)"
    }
}

/**
 * Opens a packet channel over [over], a [DatagramLink] of one's own, with one fixed peer: what goes out is addressed to [peer] and
 * what comes in is taken as from it. The link never sees an address it does not know: for a link without addresses, [peer] is the
 * one key it uses, [PeerKey.Unknown] by default.
 *
 * The channel belongs to this owner, as a channel of `openUdp` does: it ends with the owner's shutdown, or earlier through
 * `close(how)`; what is queued that the link never took is in the report. The config gives the observer, the recording, the memory
 * and the clocks. [slots] is how many datagrams the channel queues to send and takes at once, and how large one is; a datagram larger
 * than a slot is refused to send ([com.ditchoom.io.datagram.DatagramSend.Dropped.TooBig]) and dropped and counted when received.
 *
 * The link is the caller's to write, and a channel is driven the way the link says it wakes: [DatagramLink.waits] must be
 * [LinkWaits.Callbacks], and the link calls its [com.ditchoom.io.datagram.LoopWake.fire] when it has news (a datagram arrived, room
 * came again after "no room", it ended). Any other wait answers [DatagramsNotOpened.WaitNotServed]. Closing the channel closes the link.
 */
suspend fun ConnectionScope.openDatagrams(
    over: DatagramLink,
    peer: PeerKey = PeerKey.Unknown,
    slots: DatagramSlots = DatagramSlots.Standard,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<OnePeerDatagramChannel, DatagramsNotOpened> {
    refusal()?.let { return Outcome.failed(DatagramsNotOpened.OwnerEnded(it)) }
    val waits = over.waits
    if (waits !is LinkWaits.Callbacks) return Outcome.failed(DatagramsNotOpened.WaitNotServed(waits))
    val factory = config.bufferFactory
    val slotBytes = slots.bytes.inWholeBytes.toInt()
    val outbox = DatagramOutbox(over, factory, slots.count, slotBytes)
    val inbox = DatagramInbox(factory, slots.count, slotBytes)
    val linked = LinkedChannel(over, peer, outbox, inbox, CutDatagrams(slots.bytes))
    val channel: OnePeerDatagramChannel = linked
    val opened =
        holdingChannel(
            channel,
            onThrow,
            config,
            ChannelOn.NoChoice,
            name = "datagrams",
            body = { LinkedBody(linked, over, outbox, inbox) },
        ) { c, owned -> OwnedOnePeer(c, owned, ChannelOn.NoChoice) }
    return opened.fold(
        {
            linked.start(waits)
            Outcome.ok(it)
        },
        {
            // Nobody will use them: the owner ended while they were made. The link stays the caller's.
            outbox.free()
            inbox.free()
            Outcome.failed(DatagramsNotOpened.OwnerEnded(it))
        },
    )
}

/** [openDatagrams] on this owner, then [block] with the channel as its receiver; the channel ends when [block] ends. */
suspend fun <R> ConnectionScope.openDatagrams(
    over: DatagramLink,
    peer: PeerKey = PeerKey.Unknown,
    slots: DatagramSlots = DatagramSlots.Standard,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend OnePeerDatagramChannel.() -> R,
): Outcome<R, DatagramsNotOpened> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return openDatagrams(over, peer, slots, config, onThrow).fold(
        { channel -> Outcome.ok((channel as OwnedChannel).owned.runBlock(channel, block)) },
        { Outcome.failed(it) },
    )
}

/** [openDatagrams] with an owner of its own for [block]: the channel ends when [block] does. */
suspend fun <R> openDatagrams(
    over: DatagramLink,
    peer: PeerKey = PeerKey.Unknown,
    slots: DatagramSlots = DatagramSlots.Standard,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend OnePeerDatagramChannel.() -> R,
): Outcome<R, DatagramsNotOpened> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return connectionScope(config, onThrow) { openDatagrams(over, peer, slots, config, onThrow, block) }
}

/** What a linked channel is, to its owner: the link's queue, with every call into the link made with the channel's turn. */
internal class LinkedBody(
    private val channel: LinkedChannel,
    link: DatagramLink,
    outbox: DatagramOutbox,
    inbox: DatagramInbox,
) : LinkBody(link, outbox, inbox) {
    override fun flushQueued(): Flush = channel.underTurn { super.flushQueued() }

    override fun queuedNow(): List<PeerNotSent> = channel.underTurn { super.queuedNow() }

    override fun discardQueued() = channel.underTurn { super.discardQueued() }

    // The channel gives the inbox back itself, once nobody reads a datagram of it.
    override fun freeInbox() = Unit

    override fun closeSockets(): Failure? = channel.endWithTurn { super.closeSockets() }
}
