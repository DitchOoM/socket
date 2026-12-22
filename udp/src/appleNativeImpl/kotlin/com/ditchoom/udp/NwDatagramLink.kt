@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class, InternalIoApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.EarlyRefusal
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.LinkCapability
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkFacts
import com.ditchoom.io.datagram.LinkInfo
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.LoopWake
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.RoomWake
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.SendWait
import com.ditchoom.io.datagram.from
import com.ditchoom.udp.nw.nw_udp_cancel
import com.ditchoom.udp.nw.nw_udp_copy_local_sockaddr
import com.ditchoom.udp.nw.nw_udp_receive
import com.ditchoom.udp.nw.nw_udp_send
import com.ditchoom.udp.nw.nw_udp_set_path_handler
import com.ditchoom.udp.nw.nw_udp_set_state_handler
import com.ditchoom.udp.nw.nw_udp_start
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toCPointer
import platform.Foundation.NSData
import platform.Network.nw_connection_batch
import platform.Network.nw_connection_t
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_after
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_time
import platform.posix.memcpy
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/** Where a Network.framework connection stands, as its state handler last said. */
internal sealed interface NwLinkState {
    data object Starting : NwLinkState

    data object Ready : NwLinkState

    /** Failed or cancelled, before or after it was ready; [refusal] says why in the link vocabulary. */
    class Ended(
        val refusal: DatagramRefusal,
    ) : NwLinkState
}

/** Where a closed link stands with its connection's cancel. */
private sealed interface NwCancel {
    data object NotRequested : NwCancel

    /** Closed with sends still awaiting their completion: the last completion cancels the connection, or the drain bound does. */
    data object Draining : NwCancel

    data object Cancelled : NwCancel
}

/** Whether a completed send must wake the loop: set when a send stopped at the cap, cleared by the wake. */
private sealed interface SendGate {
    data object Flowing : SendGate

    data object Blocked : SendGate
}

/** Whether the next arrival re-arms the receive: not while the ring is full. */
private sealed interface Arming {
    data object Armed : Arming

    data object Paused : Arming
}

/**
 * One Network.framework UDP connection as a [DatagramLink], connected to one peer. It is the code the direct Apple client runs on
 * (one `nw_connection_t`, `nw_connection_batch` around a run of sends, one receive armed at a time) reached through the datagram seam,
 * and it keeps what the connection gives: the path awareness (the device's Wi-Fi to cellular moves are Network.framework's), no packet
 * info and no ECN, so a received mark is [Ecn.Unknown].
 *
 * A send hands a datagram to `nw_connection_send` while fewer than [MAX_IN_FLIGHT] await their completion; at the cap the rest wait,
 * [sendWait] says [SendWait.SocketFull], and a completion wakes the loop ([roomWake] is [RoomWake.Signalled]). Receiving is
 * completion-driven: every arrival goes to a ring the loop reads, and wakes it. Network.framework reports a send's failure only on its
 * completion, so a datagram it could not send counts as lost; a connection that failed or was cancelled refuses every later call, for
 * the reason it ended with.
 *
 * Where Darwin's `sendmsg_x` and `recvmsg_x` would plug in: not here (a connection has no descriptor to batch over) but in the any-peer
 * link, [QnetDatagramLink], by passing the spec's [UdpBatching] through [DarwinDatagramEngine].
 */
internal class NwDatagramLink(
    private val connection: nw_connection_t,
    private val peer: PeerKey,
) : DatagramLink {
    override val info: LinkInfo = LinkInfo.Builder().put(LinkFacts.EarlyRefusal, EarlyRefusal.NotGiven).build()

    private val wake = LoopWake()
    private val state = AtomicReference<NwLinkState>(NwLinkState.Starting)
    private val settled = dispatch_semaphore_create(0)
    private val inFlight = AtomicInt(0)
    private val gate = AtomicReference<SendGate>(SendGate.Flowing)
    private val arming = AtomicReference<Arming>(Arming.Armed)
    private val cancel = AtomicReference<NwCancel>(NwCancel.NotRequested)
    private val arrivals = NwArrivalRing(MAX_ARRIVALS)
    private val completed: (Int, Int) -> Unit = { _, _ -> sendCompleted() }
    private val arrived: (NSData?, Int, Int) -> Unit = { content, domain, code -> received(content, domain, code) }
    private var limit: PayloadLimit = PayloadLimit.Unknown

    // Network.framework follows the route itself (Wi-Fi to cellular) and the connection stays ready, so its path handler is the only
    // place a route change shows: each one is a new epoch, written on its queue and read by the loop. The limit is read again for it.
    // Counted on that queue, turned into an epoch by the reader: a compare-and-set over a boxed value class would compare identities.
    private val pathChanges = AtomicInt(0)
    private val route = RouteWatch()
    private var epochSeen = 0
    private var epochNow = PathEpoch.First
    private var limitEpoch = PathEpoch.First

    override val capability: LinkCapability =
        LinkCapability(SendBatching.Multi(MAX_IN_FLIGHT), ReceiveBatching.Multi(MAX_ARRIVALS))

    override val waits: LinkWaits = LinkWaits.Callbacks(wake)

    override val pathEpoch: PathEpoch
        get() {
            val changes = pathChanges.load()
            while (epochSeen < changes) {
                epochNow = epochNow.next()
                epochSeen++
            }
            return epochNow
        }

    override val roomWake: RoomWake = RoomWake.Signalled

    override var sendWait: SendWait = SendWait.Open
        private set

    /** The path's payload limit, read once the connection is ready: the interface's MTU less the headers. */
    fun limitPayloadAt(local: PeerKey) {
        limit = payloadLimitOf(local)
    }

    // ------------------------------------------------------------------------------------------------------------- start

    /** Starts the connection and waits at most [boundNanos] for it to settle; what it settled as. */
    fun start(boundNanos: Long): NwLinkState {
        nw_udp_set_state_handler(connection) { code, domain, errorCode, _, pathStatus, unsatisfiedReason, _ ->
            changed(code, domain, errorCode, pathStatus, unsatisfiedReason)
        }
        nw_udp_set_path_handler(connection) { signature -> pathChanged(signature) }
        nw_udp_start(connection)
        dispatch_semaphore_wait(settled, dispatch_time(DISPATCH_TIME_NOW, boundNanos))
        return state.load()
    }

    /** The address the connection's path leaves from, or [PeerKey.Unknown] while it has none. */
    fun localAddress(): PeerKey =
        memScoped {
            val storage = allocArray<ByteVar>(SOCKADDR_BYTES)
            if (nw_udp_copy_local_sockaddr(connection, storage, SOCKADDR_BYTES) <= 0) PeerKey.Unknown else peerKeyOfSockaddr(storage)
        }

    /** Arms the first receive, once the connection is ready. */
    fun arm() = nw_udp_receive(connection, arrived)

    /** On Network.framework's queue: the connection changed state. */
    private fun changed(
        code: Int,
        domain: Int,
        errorCode: Int,
        pathStatus: Int,
        unsatisfiedReason: Int,
    ) {
        val next =
            when (val verdict = nwConnectVerdict(code, domain, errorCode, pathStatus, unsatisfiedReason)) {
                NwConnectVerdict.Ready -> NwLinkState.Ready
                is NwConnectVerdict.Failed -> NwLinkState.Ended(refusalOfConnect(verdict.error))
                NwConnectVerdict.Pending -> return
            }
        while (true) {
            val seen = state.load()
            when (seen) {
                is NwLinkState.Ended -> return
                is NwLinkState.Ready ->
                    when (next) {
                        is NwLinkState.Ended -> if (state.compareAndSet(seen, next)) break
                        is NwLinkState.Ready, is NwLinkState.Starting -> return
                    }
                is NwLinkState.Starting -> if (state.compareAndSet(seen, next)) break
            }
        }
        dispatch_semaphore_signal(settled)
        wake.fire()
    }

    // ---------------------------------------------------------------------------------------------------------------- send

    override fun maxPayload(peer: PeerKey): PayloadLimit {
        val now = pathEpoch
        if (now != limitEpoch) {
            // A new path may carry more or less: read its interface again, and say nothing where the platform tells nothing.
            limit = payloadLimitOf(localAddress())
            limitEpoch = now
        }
        return limit
    }

    /**
     * On Network.framework's queue: the connection's path updated, and [signature] names the route it now takes. Network.framework
     * also reports the path as it first attaches it and on updates that change nothing, so only a ready link whose route differs from
     * the last one it heard is a new [PathEpoch]: a layer that sees the epoch move asks the path again.
     */
    internal fun pathChanged(signature: Long) {
        if (route.heard(signature) && state.load() is NwLinkState.Ready) {
            pathChanges.incrementAndFetch()
            wake.fire()
        }
    }

    override fun send(records: SendRecords): SendResult {
        val count = records.count
        val ended = state.load()
        if (ended is NwLinkState.Ended) return refusedSend(ended.refusal, records)
        if (count == 0) return took(0)
        val base =
            (
                records.memory.nativeMemoryAccess ?: return SendResult.Refused(
                    DatagramRefusal.LinkRefusal.Broken.Invalid,
                )
            ).nativeAddress
        var handed = 0
        nw_connection_batch(connection) {
            while (handed < count && inFlight.incrementAndFetch() <= MAX_IN_FLIGHT) {
                val at = (base + records.offset(handed)).toCPointer<ByteVar>()
                if (at == null) inFlight.decrementAndFetch() else nw_udp_send(connection, at, records.length(handed), completed)
                handed++
            }
        }
        for (i in 0 until handed) records.settle(i, RecordOutcome.Sent)
        if (handed == count) {
            sendWait = SendWait.Open
            return took(count)
        }
        // The increment that found the cap full took no place. A completion from now on wakes the loop; one that came before the mark
        // found nothing to wake, so the loop is told now.
        inFlight.decrementAndFetch()
        gate.store(SendGate.Blocked)
        if (inFlight.load() < MAX_IN_FLIGHT && gate.compareAndSet(SendGate.Blocked, SendGate.Flowing)) wake.fire()
        records.settle(handed, RecordOutcome.WouldBlock)
        sendWait = SendWait.SocketFull
        return took(handed)
    }

    /** A connection that ended refuses a call for the reason it ended with: a refusal about the peer is that peer's records', the rest the call's. */
    private fun refusedSend(
        refusal: DatagramRefusal,
        records: SendRecords,
    ): SendResult {
        if (refusal !is DatagramRefusal.PeerRefusal) return SendResult.Refused(refusal.forPass())
        val outcome = RecordOutcome.Refused(refusal)
        for (i in 0 until records.count) records.settle(i, outcome)
        return took(records.count)
    }

    private var tooks = emptyArray<SendResult>()

    private fun took(count: Int): SendResult {
        if (count >= tooks.size) tooks = Array<SendResult>(maxOf(count + 1, tooks.size * 2)) { SendResult.Took(it) }
        return tooks[count]
    }

    /** On Network.framework's queue: a send completed. The last one of a closed link cancels the connection. */
    private fun sendCompleted() {
        if (inFlight.decrementAndFetch() == 0 && cancel.load() == NwCancel.Draining) cancelOnce()
        if (gate.compareAndSet(SendGate.Blocked, SendGate.Flowing)) wake.fire()
    }

    // ------------------------------------------------------------------------------------------------------------- receive

    private var gots = emptyArray<ReceiveResult>()
    private var backlogs = emptyArray<ReceiveResult>()

    override fun receive(into: ReceiveRecords): ReceiveResult {
        val memory =
            (
                into.memory.nativeMemoryAccess ?: return ReceiveResult.Refused(
                    DatagramRefusal.LinkRefusal.Broken.Invalid,
                )
            ).nativeAddress
        val slot = into.slotBytes
        var got = 0
        var cut = 0
        while (got + cut < into.capacity) {
            val arrival = arrivals.peek()
            if (arrival is NwArrival.Waiting) break
            if (arrival is NwArrival.Ended) {
                if (got + cut == 0) return endedReceive()
                break
            }
            val content = (arrival as NwArrival.Datagram).content
            val length = content.length.toInt()
            if (length > slot) {
                into.truncated()
                arrivals.pop()
                cut++
                continue
            }
            memcpy((memory + got.toLong() * slot).toCPointer<ByteVar>(), content.bytes, length.convert())
            into.fill(got, got * slot, length)
            into.from(got, peer)
            arrivals.pop()
            got++
        }
        if (arrivals.hasRoom() && arming.compareAndSet(Arming.Paused, Arming.Armed)) arm()
        if (got + cut == 0) return if (state.load() is NwLinkState.Ended) endedReceive() else ReceiveResult.Empty
        return resultOf(got, arrivals.peek() is NwArrival.Datagram)
    }

    /** What an ended connection says to a read: an error an earlier send drew carries nothing to read, anything else is the call's refusal. */
    private fun endedReceive(): ReceiveResult {
        val ended = state.load()
        val refusal = if (ended is NwLinkState.Ended) ended.refusal else DatagramRefusal.LinkRefusal.Closed
        return when (refusal) {
            DatagramRefusal.PeerRefusal.Unreachable.Port, DatagramRefusal.PeerRefusal.Unreachable.Host -> tellOnce(refusal)
            DatagramRefusal.LinkRefusal.NetworkGone -> ReceiveResult.Empty
            else -> ReceiveResult.Refused(refusal.forPass())
        }
    }

    /** The peer's answer that ended the connection: a hint, told by one read, as a socket's pending error is. */
    private fun tellOnce(refusal: DatagramRefusal): ReceiveResult {
        if (refusal !is DatagramRefusal.PeerRefusal || peerAnswer == PeerAnswer.Told) return ReceiveResult.Empty
        peerAnswer = PeerAnswer.Told
        return ReceiveResult.PeerRefused(peer, refusal)
    }

    private enum class PeerAnswer { NotTold, Told }

    private var peerAnswer = PeerAnswer.NotTold

    private fun resultOf(
        count: Int,
        backlog: Boolean,
    ): ReceiveResult {
        if (count >= gots.size) {
            val size = maxOf(count + 1, gots.size * 2)
            gots = Array<ReceiveResult>(size) { ReceiveResult.Got(it) }
            backlogs = Array<ReceiveResult>(size) { ReceiveResult.Backlog(it) }
        }
        return if (backlog) backlogs[count] else gots[count]
    }

    /** On Network.framework's queue: one receive completed. The next is armed only while the ring has room. */
    private fun received(
        content: NSData?,
        domain: Int,
        code: Int,
    ) {
        if (content == null || code != 0) {
            // The connection's own end (a failure, or our cancel) is told by its state handler; an error only a receive saw ends it here.
            val seen = state.load()
            if (seen is NwLinkState.Ready) state.compareAndSet(seen, NwLinkState.Ended(nwRefusal(domain, code)))
            arrivals.add(NwArrival.Ended)
        } else {
            arrivals.add(NwArrival.Datagram(content))
            if (arrivals.hasRoom()) arm() else arming.store(Arming.Paused)
        }
        wake.fire()
    }

    override fun forget(peer: PeerKey) = Unit

    // --------------------------------------------------------------------------------------------------------------- close

    /** Whether the connection is still usable: it neither failed nor was closed. */
    fun isOpen(): Boolean = state.load() !is NwLinkState.Ended

    /**
     * Ends the connection for every later call, and cancels it once the sends it holds have completed, or [DRAIN_BOUND_NANOS] from now
     * if one never does: a cancel discards the sends Network.framework still holds, and a closing client's last datagram is its
     * CONNECTION_CLOSE.
     */
    override fun close(): LinkClosed {
        state.store(NwLinkState.Ended(DatagramRefusal.LinkRefusal.Closed))
        if (!cancel.compareAndSet(NwCancel.NotRequested, NwCancel.Draining)) return LinkClosed.Closed
        if (inFlight.load() == 0) {
            cancelOnce()
        } else {
            dispatch_after(
                dispatch_time(DISPATCH_TIME_NOW, DRAIN_BOUND_NANOS),
                dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.convert(), 0u),
            ) {
                cancelOnce()
            }
        }
        return LinkClosed.Closed
    }

    private fun cancelOnce() {
        if (cancel.compareAndSet(NwCancel.Draining, NwCancel.Cancelled)) nw_udp_cancel(connection)
    }

    /** Cancels the connection at once, for a connection that never became a link. */
    fun abandon() {
        state.store(NwLinkState.Ended(DatagramRefusal.LinkRefusal.Closed))
        cancel.store(NwCancel.Cancelled)
        nw_udp_cancel(connection)
    }

    companion object {
        private const val SOCKADDR_BYTES = 128

        /** Sends awaiting their completion before the rest of a pass waits. */
        const val MAX_IN_FLIGHT = 16

        /** Datagrams received and not yet read before receiving pauses. */
        const val MAX_ARRIVALS = 64

        /** How long a closed link waits for its sends to complete before the connection is cancelled with them. */
        const val DRAIN_BOUND_NANOS = 1_000_000_000L
    }
}
