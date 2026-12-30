@file:OptIn(
    ExperimentalSansIoApi::class,
    ExperimentalForeignApi::class,
    ExperimentalAtomicApi::class,
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.EarlyRefusal
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.LinkCapability
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkFacts
import com.ditchoom.io.datagram.LinkFamilies
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.LoopWake
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerFamily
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
import com.ditchoom.io.datagram.truncated
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.udp.nw.nw_udp_copy_local_sockaddr
import com.ditchoom.udp.nw.nw_udp_keep_sender
import com.ditchoom.udp.nw.nw_udp_send_kept
import com.ditchoom.udp.nw.nw_udp_send_pass
import com.ditchoom.udp.nw.nw_udp_start
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toCPointer
import platform.Foundation.NSData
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
import kotlin.concurrent.atomics.incrementAndFetch

/** Where a Network.framework connection stands, as its state handler last said. */
internal sealed interface NwLinkState {
    data object Starting : NwLinkState

    /**
     * The connection says ready, and its path has not yet named the address it leaves from: not open, because an open link states its local
     * address, and a wildcard with port 0 would be a false one. The path's next update moves it to [Ready], and so does any later ask
     * ([NwDatagramLink.locate]); the open's bound ends it as [readyWithoutAddress].
     *
     * Network.framework's handlers for one connection run on one global concurrent queue ([nw_udp_start]), not a serial one: the state
     * handler and the path handler can run at the same time. What keeps that safe is the compare-and-set of [movedBy] (a state only moves
     * forward) and the ask that follows every move into [Unlocated], so an address heard before the move is not lost.
     */
    data object Unlocated : NwLinkState

    data object Ready : NwLinkState

    /** Failed or cancelled, before or after it was ready; [refusal] says why in the link vocabulary. */
    class Ended(
        val refusal: DatagramRefusal,
    ) : NwLinkState
}

/** Whether a link's state moves for what it heard. */
internal sealed interface NwMove {
    class To(
        val state: NwLinkState,
    ) : NwMove

    data object Stays : NwMove
}

private fun moveTo(
    arrived: NwLinkState,
    goes: Boolean,
): NwMove = if (goes) NwMove.To(arrived) else NwMove.Stays

/** Where [this] goes when [arrived] is what the connection says now, or [NwMove.Stays]: an ended one stays, and a ready one only ends. */
internal fun NwLinkState.movedBy(arrived: NwLinkState): NwMove =
    when (this) {
        is NwLinkState.Ended -> NwMove.Stays
        is NwLinkState.Starting -> moveTo(arrived, arrived !is NwLinkState.Starting)
        is NwLinkState.Unlocated -> moveTo(arrived, arrived is NwLinkState.Ready || arrived is NwLinkState.Ended)
        is NwLinkState.Ready -> moveTo(arrived, arrived is NwLinkState.Ended)
    }

/**
 * Where an [Unlocated][NwLinkState.Unlocated] link goes when the path, asked again, names [local]: [Ready][NwLinkState.Ready] when it names an
 * address, [NwMove.Stays] when it still names none, and for a link in any other state (only an unlocated one waits for an address).
 */
internal fun NwLinkState.locatedBy(local: PeerKey): NwMove = if (this is NwLinkState.Unlocated) movedBy(readyWhen(local)) else NwMove.Stays

/**
 * How a link that is not open ends when its open's bound is up: a connection that was ready but whose path never named an address says so
 * ([NW_CODE_READY_WITHOUT_ADDRESS], a refusal of Network.framework's own domain), any other that never settled is [DatagramRefusal.LinkRefusal.NetworkGone].
 */
internal fun NwLinkState.endedAtBound(): NwLinkState.Ended =
    NwLinkState.Ended(
        if (this is NwLinkState.Unlocated) readyWithoutAddress() else DatagramRefusal.LinkRefusal.NetworkGone,
    )

/** What a ready connection is: [Ready][NwLinkState.Ready] when its path names where it leaves from (a family and a port), else not yet. */
internal fun readyWhen(local: PeerKey): NwLinkState =
    if (local.family != PeerFamily.Unknown && local.port != 0) NwLinkState.Ready else NwLinkState.Unlocated

/** What a link's sends call Kotlin by. The blocks hold the link, and the link holds them: let go of with the connection. */
private sealed interface Sender {
    class Kept(
        val blocks: List<*>,
    ) : Sender

    data object LetGo : Sender
}

/** The pass whose datagrams the batch hands over. The loop thread's. */
private sealed interface Pass {
    data object None : Pass

    /** One for each outbox that sends on the link, which is one for its life: a pass makes none. */
    class Of(
        val records: SendRecords,
    ) : Pass {
        /** Where the records' memory is, and how many Network.framework took. */
        var base = 0L
        var handed = 0

        /** The blocks this pass goes out by, whatever a close does meanwhile. Let go of when the pass is over. */
        var by: Sender = Sender.LetGo
    }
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
 * the reason it ended with. A connection that delivers nothing more is replaced under the link
 * ([NwUdpConnection]).
 *
 * Where Darwin's `sendmsg_x` and `recvmsg_x` would plug in: not here (a connection has no descriptor to batch over) but in the any-peer
 * link, [QnetDatagramLink], by passing the spec's [UdpBatching] through [DarwinDatagramEngine].
 */
internal class NwDatagramLink(
    first: nw_connection_t,
    private val peer: PeerKey,
    fragmentation: Fragmentation,
    /** Which address [first] was asked to leave from. */
    val from: LeavesFrom,
) : DatagramLink,
    NwReceiveSink {
    // Network.framework tells nothing of a datagram but its bytes, and takes nothing for one but its bytes.
    override val info: LinkInfo =
        LinkInfo
            .Nothing
            .with(LinkFacts.Peer, peer)
            .with(LinkFacts.EarlyRefusal, EarlyRefusal.NotGiven)
            .with(LinkFacts.Fragmentation, setTo(fragmentation))
            .with(LinkFacts.Families, if (peer.family == PeerFamily.V4) LinkFamilies.V4 else LinkFamilies.V6)

    // Not started yet, so neither handler is called before this link is whole.
    private val connection = NwUdpConnection(NwUdpWire.Connection(first), ::changed, ::pathChanged)
    private val wake = LoopWake()
    private val results = PassResults()
    private val state = AtomicReference<NwLinkState>(NwLinkState.Starting)
    private val settled = dispatch_semaphore_create(0)
    private val places = SendPlaces(MAX_IN_FLIGHT, room = wake::fire, cancelled = ::cancelConnection)
    private val pause = ReceivePause()
    private val arrivals = NwArrivalRing(MAX_ARRIVALS)
    private val sender = AtomicReference<Sender>(Sender.Kept(nw_udp_keep_sender(::handOver) { _, _ -> places.giveBack() }))
    private var pass: Pass = Pass.None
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
        nw_udp_start(connection.connection)
        dispatch_semaphore_wait(settled, dispatch_time(DISPATCH_TIME_NOW, boundNanos))
        locate()
        return state.load()
    }

    /** Starts the connection and returns: its state handler wakes the loop once it settled, as ended if it did not within [boundNanos]. */
    fun startWithin(boundNanos: Long) {
        nw_udp_start(connection.connection)
        dispatch_after(
            dispatch_time(DISPATCH_TIME_NOW, boundNanos),
            dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.convert(), 0u),
        ) {
            // One more ask before giving up: a path that named its address after the last one heard opens the link.
            locate()
            if (moved(state.load().endedAtBound(), unlessReady = true)) wake.fire()
        }
    }

    /** Where the connection stands now. */
    fun now(): NwLinkState = state.load()

    /** The address the connection's path leaves from, or [PeerKey.Unknown] while it has none. */
    fun localAddress(): PeerKey =
        memScoped {
            val storage = allocArray<ByteVar>(SOCKADDR_BYTES)
            if (nw_udp_copy_local_sockaddr(connection.connection, storage, SOCKADDR_BYTES) <=
                0
            ) {
                PeerKey.Unknown
            } else {
                peerKeyOfSockaddr(storage)
            }
        }

    /** Arms the first receive, once the connection is ready. */
    fun arm() = connection.receive(this)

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
                NwConnectVerdict.Ready -> readyWhen(localAddress())
                is NwConnectVerdict.Failed -> NwLinkState.Ended(refusalOfConnect(verdict.error))
                NwConnectVerdict.Pending -> return
            }
        if (moved(next, unlessReady = false)) announce(next)
        // The path handler runs on the same concurrent queue, so it may have heard the address while this link was still Starting and left it
        // there (it only looks at an Unlocated link): ask once more now that the state says Unlocated, after the move and so after that read.
        if (next is NwLinkState.Unlocated) locate()
    }

    /**
     * Asks the path again whether it names the address this connection leaves from, and opens the link if it does. Called at every moment
     * something is heard (the path handler, the state handler once it is Unlocated, [NwLinkInTheMaking.settle], the open's bound before it
     * gives up): no timer of its own. A receive is never one of them: the first receive is armed only once the link is open.
     */
    fun locate() {
        val seen = state.load()
        if (seen !is NwLinkState.Unlocated) return
        when (val move = seen.locatedBy(localAddress())) {
            NwMove.Stays -> return
            // Another handler that moved it announced it.
            is NwMove.To -> if (state.compareAndSet(seen, move.state)) announce(move.state)
        }
    }

    /** Moves the state to [next] when [movedBy] says it goes; false when it stays. */
    private fun moved(
        next: NwLinkState,
        unlessReady: Boolean,
    ): Boolean {
        while (true) {
            val seen = state.load()
            if (unlessReady && (seen is NwLinkState.Ready || seen is NwLinkState.Ended)) return false
            when (val move = seen.movedBy(next)) {
                NwMove.Stays -> return false
                is NwMove.To -> if (state.compareAndSet(seen, move.state)) return true
            }
        }
    }

    /** A state that opens or ends the link is told to whoever waits; one that is not open yet is not. */
    private fun announce(now: NwLinkState) {
        if (now is NwLinkState.Unlocated) return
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
        // A ready connection whose path had no address yet is open from the update that names one.
        locate()
        if (route.heard(signature) && state.load() is NwLinkState.Ready) {
            pathChanges.incrementAndFetch().let { }
            wake.fire()
        }
    }

    override fun send(records: SendRecords): SendResult {
        val count = records.count
        results.sending(count)
        val ended = state.load()
        if (ended is NwLinkState.Ended) return refusedSend(ended.refusal, records)
        if (count == 0) return results.took(0)
        val base =
            (
                records.memory.nativeMemoryAccess ?: return SendResult.Refused(
                    DatagramRefusal.LinkRefusal.Broken.Invalid,
                )
            ).nativeAddress
        val pass = passOf(records)
        pass.base = base
        pass.handed = 0
        when (val by = sender.load()) {
            is Sender.Kept -> {
                pass.by = by
                nw_udp_send_pass(connection.connection, by.blocks)
                pass.by = Sender.LetGo
            }
            Sender.LetGo -> return SendResult.Refused(DatagramRefusal.LinkRefusal.Closed)
        }
        val handed = pass.handed
        for (i in 0 until handed) records.settle(i, RecordOutcome.Sent)
        if (handed == count) {
            sendWait = SendWait.Open
            return results.took(count)
        }
        places.full()
        records.settle(handed, RecordOutcome.WouldBlock)
        sendWait = SendWait.SocketFull
        return results.took(handed)
    }

    private fun passOf(records: SendRecords): Pass.Of {
        val last = pass
        if (last is Pass.Of && last.records === records) return last
        return Pass.Of(records).also { pass = it }
    }

    /** Inside the batch, on the loop's thread: as many of the pass as have a place. */
    private fun handOver() {
        val now = pass
        if (now !is Pass.Of) return
        val by = now.by
        if (by !is Sender.Kept) return
        val carrying = connection.connection
        val count = now.records.count
        while (now.handed < count && places.take()) {
            val at = (now.base + now.records.offset(now.handed)).toCPointer<ByteVar>()
            if (at == null) places.giveBack() else nw_udp_send_kept(carrying, at, now.records.length(now.handed), by.blocks)
            now.handed++
        }
    }

    /** A connection that ended refuses a call for the reason it ended with: a refusal about the peer is that peer's records', the rest the call's. */
    private fun refusedSend(
        refusal: DatagramRefusal,
        records: SendRecords,
    ): SendResult {
        if (refusal !is DatagramRefusal.PeerRefusal) return SendResult.Refused(refusal.forPass())
        val outcome = RecordOutcome.Refused(refusal)
        for (i in 0 until records.count) records.settle(i, outcome)
        return results.took(records.count)
    }

    // ------------------------------------------------------------------------------------------------------------- receive

    override fun receive(into: ReceiveRecords): ReceiveResult {
        val memory =
            (
                into.memory.nativeMemoryAccess ?: return ReceiveResult.Refused(
                    DatagramRefusal.LinkRefusal.Broken.Invalid,
                )
            ).nativeAddress
        val slot = into.slotBytes
        results.receiving(into.capacity)
        var got = 0
        var cut = 0
        while (got + cut < into.capacity) {
            val arrival = arrivals.peek()
            if (arrival == NwArrivalKind.Waiting) break
            if (arrival == NwArrivalKind.Ended) {
                if (got + cut == 0) return endedReceive()
                break
            }
            val content = arrivals.content()
            val length = content.length.toInt()
            if (length > slot) {
                into.truncated(peer)
                arrivals.pop()
                cut++
                continue
            }
            if (length > 0) memcpy((memory + got.toLong() * slot).toCPointer<ByteVar>(), content.bytes, length.convert())
            into.fill(got, got * slot, length)
            into.from(got, peer)
            arrivals.pop()
            got++
        }
        pause.read(arrivals::hasRoom, ::arm)
        if (got + cut == 0) return if (state.load() is NwLinkState.Ended) endedReceive() else ReceiveResult.Empty
        return if (arrivals.peek() == NwArrivalKind.Datagram) results.backlog(got) else results.got(got)
    }

    /** What an ended connection says to a read: an error an earlier send drew carries nothing to read, anything else is the call's refusal. */
    private fun endedReceive(): ReceiveResult {
        val ended = state.load()
        val refusal = if (ended is NwLinkState.Ended) ended.refusal else DatagramRefusal.LinkRefusal.Closed
        return when (refusal) {
            is DatagramRefusal.PeerRefusal.Unreachable -> tellOnce(refusal)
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

    /** On Network.framework's queue: a datagram arrived. The next receive is armed only while the ring has room. */
    override fun datagram(content: NSData) {
        arrivals.addDatagram(content)
        pause.arrived(arrivals::hasRoom, ::arm)
        wake.fire()
    }

    /** On Network.framework's queue: the receive ended. */
    override fun ended(
        domain: Int,
        code: Int,
    ) {
        // The connection's own end (a failure, or our cancel) is told by its state handler; an error only a receive saw ends it here.
        val seen = state.load()
        if (seen is NwLinkState.Ready) state.compareAndSet(seen, NwLinkState.Ended(nwRefusal(domain, code))).let { }
        arrivals.addEnded()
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
        when (places.drain()) {
            Drain.Begun, Drain.Over -> Unit
            Drain.Waits ->
                dispatch_after(
                    dispatch_time(DISPATCH_TIME_NOW, DRAIN_BOUND_NANOS),
                    dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.convert(), 0u),
                ) {
                    places.cancelNow()
                }
        }
        return LinkClosed.Closed
    }

    private fun cancelConnection() {
        connection.cancel()
        sender.store(Sender.LetGo)
    }

    /** Cancels the connection at once, for a connection that never became a link. */
    fun abandon() {
        state.store(NwLinkState.Ended(DatagramRefusal.LinkRefusal.Closed))
        places.abandon()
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
