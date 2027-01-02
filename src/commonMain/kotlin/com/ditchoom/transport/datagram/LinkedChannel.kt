@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(
    ExperimentalIoApi::class,
    ExperimentalSansIoApi::class,
    InternalIoApi::class,
    ExperimentalAtomicApi::class,
    ExperimentalDatagramApi::class,
)

package com.ditchoom.transport.datagram

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramInbox
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.datagram.SendFragmentation
import com.ditchoom.io.datagram.SendMark
import com.ditchoom.io.datagram.SendOptions
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Put
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.coroutines.resume

/**
 * One thread at a time into a link, without a loop of ours: whoever has news for the link ([request], the link's own wake on any
 * thread) or work of its own to do ([exclusive], a send) takes the turn, and a request that comes while another thread has it is not
 * lost: the holder passes once more before it lets go. [request] never waits, so a link may wake from inside its own `send`.
 */
internal class LinkLane(
    private val pass: () -> Unit,
) {
    private val state = AtomicInt(IDLE)

    /** A wake: a pass runs now on this thread, or, when another thread has the turn, once more after its own. Never waits. */
    fun request() {
        while (true) {
            when (state.load()) {
                IDLE ->
                    if (state.compareAndSet(IDLE, RUNNING)) {
                        pass()
                        drain()
                        return
                    }
                RUNNING -> if (state.compareAndSet(RUNNING, AGAIN)) return
                else -> return
            }
        }
    }

    /** Runs [block] with the turn, waiting for it (a pass is short and never blocks), then any pass asked for meanwhile. */
    inline fun <R> exclusive(block: () -> R): R {
        enter()
        try {
            return block()
        } finally {
            drain()
        }
    }

    @PublishedApi
    internal fun enter() {
        while (!state.compareAndSet(IDLE, RUNNING)) {
            // A pass of another thread is short: it never blocks.
        }
    }

    @PublishedApi
    internal fun drain() {
        while (!state.compareAndSet(RUNNING, IDLE)) {
            state.store(RUNNING)
            pass()
        }
    }

    private companion object {
        const val IDLE = 0
        const val RUNNING = 1
        const val AGAIN = 2
    }
}

/** Where a linked channel is in its life. */
private sealed interface Phase {
    data object Open : Phase

    class Ended(
        val end: End,
    ) : Phase
}

/** Who waits for a datagram. */
private sealed interface Parked {
    data object Nobody : Parked

    class Receiver(
        val continuation: CancellableContinuation<Unit>,
    ) : Parked
}

private val NO_PEER: SocketAddress = SocketAddress(IpAddress.V4(0), Port(1))

/**
 * A one-peer channel over somebody's [DatagramLink] that wakes us itself ([LinkWaits.Callbacks]): what `openDatagrams` answers. Our
 * own [send] queues into the outbox and passes at once; the link's wake passes too, so a datagram that arrives is lent to the
 * waiting receive without a thread of ours in between. A pass sends what is queued, then (when the last pass's datagrams are all taken)
 * receives into the inbox; the receiver reads the inbox's slots where they are.
 */
@InternalSocketApi
internal class LinkedChannel(
    private val link: DatagramLink,
    private val key: PeerKey,
    private val outbox: DatagramOutbox,
    private val inbox: DatagramInbox,
    override val cut: CutDatagrams,
) : OnePeerDatagramChannel,
    DropsWhatIsCut {
    private val lane = LinkLane(::pass)
    private val phase = AtomicReference<Phase>(Phase.Open)
    private val parked = AtomicReference<Parked>(Parked.Nobody)
    private val receiving = AtomicBoolean(false)

    // Datagrams the last pass put in the inbox and the receive has not taken, and the slot the next one is in.
    private val pending = AtomicInt(0)
    private var nextSlot = 0

    // The link has, or may have, more to receive: set by its wake and by a full pass, cleared by a receive that found nothing.
    private val moreMayWait = AtomicBoolean(true)
    private var cutSeen = 0L
    private val lender = DatagramLender()

    // The inbox is freed by whoever is last out once the channel ended: the receiver, with a datagram lent, or the end.
    private val readers = AtomicInt(0)

    override val inARow = InlineRun()

    override val peer: SocketAddress = NO_PEER
    override val localAddress: LocalAddress = LocalAddress.Unknown
    override val capabilities: DatagramCapabilities = DatagramCapabilities.None
    override val delivery: DatagramDelivery = DatagramDelivery.Raw
    override val isOpen: Boolean get() = phase.load() === Phase.Open

    override val maxPayload: ByteCount
        get() =
            link
                .maxPayload(
                    key,
                ).fold(known = { minOf(it.inWholeBytes, outbox.slotBytes.toLong()).bytes }, unknown = { outbox.slotBytes.bytes })

    /** The link wakes us: there is news for the next pass. Any thread. */
    fun wake() {
        moreMayWait.store(true)
        lane.request()
    }

    /** The first pass, and what wakes the next ones. */
    fun start(wakes: LinkWaits.Callbacks) {
        wakes.wake.install(::wake)
        lane.request()
    }

    override fun send(payload: ReadBuffer): DatagramSend = send(payload, DatagramSendOptions.Default)

    override fun send(
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend {
        if (phase.load() !== Phase.Open) return DatagramSend.Dropped.Closed
        if (payload.remaining() > outbox.slotBytes || payload.remaining().bytes > maxPayload) return DatagramSend.Dropped.TooBig
        return lane.exclusive {
            if (phase.load() !== Phase.Open) {
                DatagramSend.Dropped.Closed
            } else {
                when (outbox.put(key, PeerKey.Unknown, payload, options.asRecord())) {
                    Put.Taken -> {
                        pass()
                        DatagramSend.Sent
                    }
                    else -> DatagramSend.Dropped.Full
                }
            }
        }
    }

    /** One pass, with the turn. */
    private fun pass() {
        if (phase.load() !== Phase.Open) return
        try {
            flush()
            if (pending.load() == 0 && moreMayWait.exchange(false)) receive()
        } catch (t: Throwable) {
            ended(End.Threw(t))
        }
        if (pending.load() > 0) wakeReceiver()
    }

    private fun flush() {
        while (outbox.count > 0) {
            when (val sent = link.send(outbox)) {
                is SendResult.Took -> {
                    outbox.consume(sent.count)
                    // What the link did not take it says it will take when it wakes us; nothing is spun on.
                    if (outbox.count > 0) return
                }
                is SendResult.Refused -> {
                    ended(lost(sent.refusal))
                    return
                }
            }
        }
    }

    private fun receive() {
        var passes = 0
        while (passes++ < MOST_PASSES) {
            val got = link.receive(inbox)
            val count =
                when (got) {
                    is ReceiveResult.Got -> got.count
                    is ReceiveResult.Backlog -> got.count
                    // A hint about one peer that the layer above acts on by its own timer: the link is as open as before.
                    ReceiveResult.Empty, is ReceiveResult.PeerRefused -> 0
                    is ReceiveResult.Refused -> {
                        ended(lost(got.refusal))
                        return
                    }
                }
            val cutNow = inbox.truncatedCount
            while (cutSeen < cutNow) {
                cut.drop()
                cutSeen++
            }
            if (count > 0) {
                nextSlot = 0
                pending.store(count)
                moreMayWait.store(got.mayHaveMore())
                return
            }
            if (!got.mayHaveMore()) return
        }
        // A link that always says more and gives nothing: come back, and give others the turn meanwhile.
        moreMayWait.store(true)
        lane.request()
    }

    /** Whether the link has, or may have, more to receive after this answer: a full batch, or a hint about a peer. */
    private fun ReceiveResult.mayHaveMore(): Boolean = this is ReceiveResult.Backlog || this is ReceiveResult.PeerRefused

    private fun lost(refusal: com.ditchoom.io.datagram.DatagramRefusal): End =
        End.Lost(LossKind.DestroyedByOs, LossCause.Failed(LinkRefused(refusal)))

    private fun wakeReceiver() {
        when (val was = parked.exchange(Parked.Nobody)) {
            Parked.Nobody -> Unit
            is Parked.Receiver -> was.continuation.resume(Unit)
        }
    }

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        if (!receiving.compareAndSet(false, true)) return ReceiveStep.Overlapped
        try {
            while (true) {
                if (pending.load() > 0) return lendNext(handler)
                val now = phase.load()
                if (now is Phase.Ended) return DatagramReceipt.Closed(now.end)
                suspendCancellableCoroutine { continuation ->
                    val me = Parked.Receiver(continuation)
                    parked.store(me)
                    continuation.invokeOnCancellation { val _ = parked.compareAndSet(me, Parked.Nobody) }
                    // News that came between the look and the park.
                    if ((pending.load() > 0 || phase.load() !== Phase.Open) &&
                        parked.compareAndSet(me, Parked.Nobody)
                    ) {
                        continuation.resume(Unit)
                    }
                }
            }
        } finally {
            receiving.store(false)
        }
    }

    private fun lendNext(handler: DatagramHandler): ReceiveStep {
        if (!enterRead()) {
            return DatagramReceipt.Closed(
                when (val now = phase.load()) {
                    is Phase.Ended -> now.end
                    is Phase.Open -> LinkFailures.weClosed
                },
            )
        }
        val index = nextSlot
        try {
            return lender.lend(inbox.view(index), peer, inbox.mark(index), localAddress, inbox.hopLimit(index), handler)
        } finally {
            inbox.release()
            nextSlot = index + 1
            val left = pending.decrementAndFetch()
            exitRead()
            // The slots are read: the link may have more, and only a pass puts it in.
            if (left == 0 && moreMayWait.load()) lane.request()
        }
    }

    private fun enterRead(): Boolean {
        while (true) {
            val now = readers.load()
            if (now and CLOSED != 0) return false
            if (readers.compareAndSet(now, now + READER)) return true
        }
    }

    private fun exitRead() {
        val after = readers.addAndFetch(-READER)
        if (after == CLOSED) freeInbox()
    }

    /** The inbox is given back by the end when no datagram is lent, else by the reader that is last out. */
    private fun closeReads() {
        while (true) {
            val now = readers.load()
            if (now and CLOSED != 0) return
            if (readers.compareAndSet(now, now or CLOSED)) {
                if (now == 0) freeInbox()
                return
            }
        }
    }

    private fun freeInbox() = inbox.free()

    /** The channel ends as [end] says: its receive answers it, and a later send is dropped. Once. */
    fun ended(end: End) {
        if (!phase.compareAndSet(Phase.Open, Phase.Ended(end))) return
        wakeReceiver()
    }

    /** The end of the holder: [closeLink] runs with the turn, nothing is passed after, and the inbox is given back once nobody reads it. */
    fun <R> endWithTurn(closeLink: () -> R): R {
        ended(LinkFailures.weClosed)
        val closed =
            lane.exclusive {
                closeLink().also { closeReads() }
            }
        wakeReceiver()
        return closed
    }

    /** Runs [block] on the link and the queues with the turn: what the holder's end does there is never beside a pass. */
    fun <R> underTurn(block: () -> R): R = lane.exclusive(block)

    override fun close() {
        endWithTurn { }
    }

    private fun DatagramSendOptions.asRecord(): SendOptions {
        if (this === DatagramSendOptions.Default) return SendOptions.Plain
        var record = SendOptions.Plain
        record =
            when (ecn) {
                EcnPreference.OsDefault -> record
                EcnPreference.NotEct -> record.mark(SendMark.NotEct)
                EcnPreference.Ect1 -> record.mark(SendMark.Ect1)
                EcnPreference.Ect0 -> record.mark(SendMark.Ect0)
                // The sender never marks a datagram Congestion Experienced: a router does.
                EcnPreference.Ce -> record
            }
        record =
            when (val d = dscp) {
                Dscp.OsDefault -> record
                is Dscp.Code ->
                    record.dscp(
                        com.ditchoom.io.datagram
                            .Dscp(d.value),
                    )
            }
        record =
            when (val h = hopLimit) {
                HopLimitPreference.OsDefault -> record
                is HopLimitPreference.Hops -> record.hopLimit(h.value)
            }
        return when (fragmentation) {
            Fragmentation.Allowed -> record.fragmentation(SendFragmentation.Allowed)
            Fragmentation.Forbidden -> record.fragmentation(SendFragmentation.Forbidden)
        }
    }

    private companion object {
        const val MOST_PASSES = 64
        const val READER = 2
        const val CLOSED = 1
    }
}
