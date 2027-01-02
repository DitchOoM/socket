@file:OptIn(ExperimentalDatagramApi::class, ExperimentalAtomicApi::class)
@file:MustUseReturnValues

package com.ditchoom.udp

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Begins
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.io.startOwed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.Value
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CoroutineScope
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException

/**
 * Shares this bound UDP port between protocols (RFC 7983 / RFC 9443): each protocol [claim][ShareBuilder.claim]s the first bytes
 * that are its own and is handed a typed handle that is a [AnyPeerDatagramChannel], so QUIC (and so HTTP/3 and WebTransport) can
 * share port 443 with the WebRTC family (STUN/ICE, DTLS, SRTP, TURN).
 *
 * ```kotlin skip="the claims are of the protocols that share the port"
 * val shared =
 *     udp.share(scope) {
 *         val quic = claim(QuicClaim)
 *         val stun = claim(StunClaim)
 *         unclaimed(Unclaimed.Drop)
 *         quic to stun
 *     }.orReturn { return log("not sharing: $it") }
 * val (quic, stun) = shared.handles
 * ```
 *
 * ## What is checked, and when
 * Two claims over one first byte from one sender fail the call, **at open**, before any datagram is read:
 * [ClaimsOverlap]. Nothing is opened and every handle the block made is dead. A claim over no byte is [ClaimIsEmpty].
 * Where two protocols really do share a first byte (TURN ChannelData and QUIC, 64 to 79), their claims differ by [ClaimSources]
 * and are disjoint, and the check passes.
 *
 * ## How a datagram is routed
 * One reader owns the socket. It reads the datagram's first byte, indexes a 256-entry table built at open, picks the claim
 * (testing the source only where two claims share the byte) and copies the datagram into that handle's own preallocated ring.
 * Routing allocates nothing: the rings, the table and every counter exist before the first datagram. A handle reads its ring
 * with [com.ditchoom.io.datagram.receive] / [com.ditchoom.io.datagram.receiveEach], the datagram lent to the block.
 *
 * ## Backpressure
 * A handle whose ring is full drops the datagram that arrives (as a kernel socket buffer does), counted in [SharedPort.dropped]:
 * one stalled stack never stalls the reader, so never another stack.
 *
 * ## Sends
 * A handle's `send` never waits. The handles share one socket, which takes one send at a time: a send that finds another in
 * progress is queued in its handle's own outbox and goes out, in order, when that one finishes, and answers
 * [com.ditchoom.io.datagram.DatagramSend.Sent] (the datagram is taken). It answers
 * [com.ditchoom.io.datagram.DatagramSend.Dropped.Full] only when its outbox has no room (see [ShareLimits]).
 *
 * [scope] runs the one reader; cancelling it ends the port. Memory is from [bufferFactory], allocated here, freed when the port
 * ends.
 */
fun <R> AnyPeerDatagramChannel.share(
    scope: CoroutineScope,
    limits: ShareLimits = ShareLimits.Default,
    bufferFactory: BufferFactory = BufferFactory.Default,
    build: ShareBuilder.() -> R,
): Outcome<SharedPort<R>, ShareRejected> {
    val builder = ShareBuilder(this, limits, bufferFactory)
    try {
        val handles = builder.build()
        return builder.check().fold(
            ok = {
                val port = builder.open(handles)
                scope.startOwed(begins = Begins.WhileActive, work = { port.read(this@share) }) { port.readsOver() }
                Outcome.ok(port)
            },
            no = { Outcome.failed(it) },
        )
    } finally {
        // Whatever did not open (a refusal, or a block that threw) frees what the claims allocated.
        builder.abandonUnlessOpen()
    }
}

/** What a [share] block does: [claim] the first bytes of each protocol, then say what happens to [unclaimed] datagrams. */
@ExperimentalDatagramApi
class ShareBuilder internal constructor(
    private val channel: AnyPeerDatagramChannel,
    private val limits: ShareLimits,
    private val bufferFactory: BufferFactory,
) {
    private val claimed = ArrayList<ClaimedLane>()
    private val port = PortCore(channel)
    private var policy: Unclaimed = Unclaimed.Drop
    private var phase: BuilderPhase = BuilderPhase.Building

    /**
     * Claims [claim]'s first bytes and answers its stack's handle. The handle is usable once [share] has answered: a datagram is
     * routed to it from then on, and a send before then answers closed.
     */
    fun <H> claim(claim: DatagramClaim<H>): H {
        val lane = Lane(channel, claim.name, limits, bufferFactory, port)
        claimed += ClaimedLane(claim.name, claim.covers.toList(), lane)
        return claim.handle(lane)
    }

    /** What happens to a datagram no claim covers. Without this call it is [Unclaimed.Drop]. */
    fun unclaimed(policy: Unclaimed) {
        this.policy = policy
    }

    /** Whether the claims made are ones the port can serve: [Outcome.ok] or why not ([ShareRejected]). */
    internal fun check(): Outcome<Unit, ShareRejected> {
        for (i in claimed.indices) {
            val a = claimed[i]
            if (a.covers.all { it.bytes.isEmpty }) return Outcome.failed(ClaimIsEmpty(a.name))
            for (j in i until claimed.size) {
                val b = claimed[j]
                // A claim is checked against itself too (its own covers may not overlap, and the same claim made twice does),
                // but not against its own handle made once.
                for (x in a.covers.indices) {
                    for (y in (if (i == j) x + 1 else 0) until b.covers.size) {
                        val common = a.covers[x].bytes intersect b.covers[y].bytes
                        if (!common.isEmpty && a.covers[x].sources.overlaps(b.covers[y].sources)) {
                            return Outcome.failed(ClaimsOverlap(a.name, b.name, common))
                        }
                    }
                }
            }
        }
        return Outcome.ok(Unit)
    }

    internal fun abandonUnlessOpen() {
        when (phase) {
            BuilderPhase.Building -> claimed.forEach { it.lane.release() }
            BuilderPhase.Open -> Unit
        }
    }

    internal fun <R> open(handles: R): SharedPort<R> {
        val counts = port.counts
        val fallback = UnclaimedDestination(policy, counts)
        val lanes = Array(claimed.size) { claimed[it].lane }
        val table =
            Array(FIRST_BYTE_VALUES) { b ->
                val entries = claimed.flatMap { c -> c.covers.filter { b in it.bytes }.map { cover -> c.lane to cover.sources } }
                Route(
                    Array(entries.size) { entries[it].first },
                    Array(entries.size) { entries[it].second },
                    fallback,
                )
            }
        port.open(lanes)
        phase = BuilderPhase.Open
        return SharedPort(handles, channel, Router(table, counts), lanes, port)
    }

    private companion object {
        const val FIRST_BYTE_VALUES = 256
    }
}

private enum class BuilderPhase { Building, Open }

private class ClaimedLane(
    val name: String,
    val covers: List<Cover>,
    val lane: Lane,
)

/**
 * A port shared between protocols, as [share] opened it: the [handles] its block made, and the port's end. The port ends with
 * [close], or when its [CoroutineScope] is cancelled, or when the socket ends; every handle then
 * answers the end the socket had.
 */
@ExperimentalDatagramApi
class SharedPort<out R> internal constructor(
    /** What the [share] block answered: the handles. */
    val handles: R,
    private val channel: AnyPeerDatagramChannel,
    internal val router: Router,
    private val lanes: Array<Lane>,
    private val memory: PortCore,
) {
    /** How the socket ended; closed by this side where its reader was cancelled. */
    private val over = AtomicReference(DatagramReceipt.Closed())

    /** The bound local endpoint every handle shares (ICE local-candidate gathering). */
    val localAddress: SocketAddress get() = channel.localAddress

    /** What the port dropped so far, by cause. */
    fun dropped(): SharedDropCounts = router.counts.snapshot(lanes)

    /** Closes the socket and ends every handle. Idempotent. */
    fun close() {
        channel.close()
    }

    internal suspend fun read(source: AnyPeerDatagramChannel) {
        try {
            over.store(source.receiveEach { datagram -> router.route(datagram) })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (thrown: Throwable) {
            over.store(DatagramReceipt.Closed(End.Threw(thrown)))
            throw thrown
        }
    }

    /**
     * Whatever ended the read side (close, cancellation, a socket error, a handler that threw): every handle must see it, or a consumer parked
     * on one would wait for ever.
     */
    internal fun readsOver() {
        val how = over.load()
        lanes.forEach { it.end(how) }
        memory.retire()
    }
}

/**
 * The sizes of what a shared port preallocates, so that routing and queuing a datagram allocate nothing. Each handle gets
 * [inboxSlots] slots and [outboxSlots] slots of [slotBytes] bytes.
 */
@Value
class ShareLimits private constructor(
    /** How many received datagrams a handle holds before one that arrives is dropped. */
    val inboxSlots: Int,
    /** How many datagrams a handle queues while another handle's send is in progress. */
    val outboxSlots: Int,
    /** The largest datagram a handle's inbox or outbox takes: a larger one received is dropped ([SharedDropCounts.oversize]); a larger one sent while the socket is busy answers Full. */
    val slotBytes: ByteCount,
) {
    /** These limits with another [inboxSlots], or the refusal [of] gives. */
    fun withInboxSlots(inboxSlots: Int): Made = of(inboxSlots, outboxSlots, slotBytes)

    /** These limits with another [outboxSlots], or the refusal [of] gives. */
    fun withOutboxSlots(outboxSlots: Int): Made = of(inboxSlots, outboxSlots, slotBytes)

    /** These limits with another [slotBytes], or the refusal [of] gives. */
    fun withSlotBytes(slotBytes: ByteCount): Made = of(inboxSlots, outboxSlots, slotBytes)

    /** What [of] made: the limits, or the refusal of the first size that holds nothing. */
    sealed interface Made {
        /** [limits] are the limits asked for. */
        @Value
        class Ok(
            val limits: ShareLimits,
        ) : Made

        /** The inbox had no slot; [given] is the count asked for. */
        @Value
        class NoInboxSlots(
            val given: Int,
        ) : Made

        /** The outbox had no slot; [given] is the count asked for. */
        @Value
        class NoOutboxSlots(
            val given: Int,
        ) : Made

        /** A slot of [given] bytes holds nothing, or more than an `Int` counts. */
        @Value
        class SlotBytesOutOfRange(
            val given: ByteCount,
        ) : Made
    }

    companion object {
        /** 64 inbox slots and 16 outbox slots of 4 KiB per handle: 320 KiB a handle. */
        val Default: ShareLimits = ShareLimits(inboxSlots = 64, outboxSlots = 16, slotBytes = 4096.bytes)

        /** The limits of the three sizes, or the refusal of the first that holds nothing. */
        fun of(
            inboxSlots: Int,
            outboxSlots: Int,
            slotBytes: ByteCount,
        ): Made =
            when {
                inboxSlots < 1 -> Made.NoInboxSlots(inboxSlots)
                outboxSlots < 1 -> Made.NoOutboxSlots(outboxSlots)
                slotBytes.inWholeBytes !in 1..Int.MAX_VALUE.toLong() -> Made.SlotBytesOutOfRange(slotBytes)
                else -> Made.Ok(ShareLimits(inboxSlots, outboxSlots, slotBytes))
            }
    }
}

/** What a shared port dropped, by cause. A port that "went quiet" is diagnosed here. */
@Value
class SharedDropCounts
    internal constructor(
        /** Datagrams no claim covered, dropped by [Unclaimed.Drop]. */
        val unclaimed: Long,
        /** Zero-length datagrams: legal UDP, with no first byte to route. */
        val empty: Long,
        /** Datagrams larger than a slot ([ShareLimits.slotBytes]). */
        val oversize: Long,
        /** Per claim name: datagrams its handle was too slow to take (inbox full) or no longer wanted (closed). */
        val byClaim: Map<String, Long>,
    )

/** Why [share] refused: the call is wrong, as built. Nothing was opened. */
@OptIn(ProtocolAuthor::class)
@ExperimentalDatagramApi
sealed interface ShareRejected : Failure {
    override val kind: FailureKind get() = FailureKind.wrongCall
}

/**
 * Claims [first] and [second] both cover [bytes] from a sender in common, so a datagram there has two owners. Make their
 * [ClaimSources] disjoint (RFC 9443's TURN and QUIC are, by relay address), or drop one claim.
 */
@Value
@ExperimentalDatagramApi
class ClaimsOverlap internal constructor(
    val first: String,
    val second: String,
    val bytes: FirstBytes,
) : ShareRejected {
    override fun toString(): String = "Failure/ClaimsOverlap(first=$first, second=$second, bytes=$bytes)"
}

/** The claim [name] covers no first byte, so it could never be handed a datagram. */
@Value
@ExperimentalDatagramApi
class ClaimIsEmpty internal constructor(
    val name: String,
) : ShareRejected {
    override fun toString(): String = "Failure/ClaimIsEmpty(name=$name)"
}
