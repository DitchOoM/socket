@file:OptIn(ExperimentalAtomicApi::class, EngineApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.UdpRelayCapsuleFault
import com.ditchoom.http.h3.webtransport.SessionPrefixed
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicSendSeam
import com.ditchoom.quic.StreamWrite
import com.ditchoom.sansio.EngineApi
import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Somebody at the far side of a relay, at [address]; [quarterId] is the relay's own prefix. One object for as long as it is known, so naming it costs nothing per datagram. */
internal open class RelayPeer(
    val address: SocketAddress,
    private val quarterId: Long,
) {
    /** The address as the wire names it: no zone, and an IPv4 one in IPv6's form is IPv4. */
    val key: PeerKey = keyOf(address)

    private val hi = key.hi
    private val lo = mappedLo(key)
    private val port = key.port
    private val naming = AtomicReference(named(NO_CONTEXT))
    private val offers = AtomicInt(NOT_YET)
    private val words = AtomicInt(NONE)

    /** Whether anything came from it since it was met. */
    val hasWritten: Boolean get() = words.load() == SOME

    fun wrote() = words.store(SOME)

    /** What goes in front of a payload of this peer's in [context], where every datagram names its peer. */
    fun naming(context: Long): SessionPrefixed<ReadBuffer> {
        val made = naming.load()
        if (made.context == context) return made.prefixed
        return named(context).also { naming.store(it) }.prefixed
    }

    /** Whether a context of its own may be offered for it: answers yes once, and once more after [mayBeOffered]. */
    fun takeOffer(): Boolean = offers.load() == NOT_YET && offers.compareAndSet(NOT_YET, OFFERED)

    /** Its context is over, and was not refused. */
    fun mayBeOffered() = offers.store(NOT_YET)

    /** Whether this is its address, in the form [AddressForm] reads one off the wire. */
    fun isAt(
        hi: Long,
        lo: Long,
        port: Int,
    ): Boolean = this.lo == lo && this.port == port && this.hi == hi

    private fun named(context: Long) = Named(context, SessionPrefixed(quarterId, NamingPeer(context, address)))

    private class Named(
        val context: Long,
        val prefixed: SessionPrefixed<ReadBuffer>,
    )

    companion object {
        private const val NOT_YET = 0
        private const val OFFERED = 1
        private const val NO_CONTEXT = 0L
        private const val NONE = 0
        private const val SOME = 1

        fun keyOf(address: SocketAddress): PeerKey = PeerKey.of(SocketAddress(address.ip.withoutZone(), address.port))

        /** The lower half of [key]'s address in the form of [AddressForm.lo]. */
        fun mappedLo(key: PeerKey): Long = if (key.family == PeerFamily.V4) MAPPED or key.lo else key.lo
    }
}

/** What an open Context ID stands for here. */
internal sealed interface ContextOf<out P> {
    data object EachNamesIts : ContextOf<Nothing>

    class One<P>(
        val peer: P,
        val prefixed: SessionPrefixed<ReadBuffer>,
    ) : ContextOf<P>
}

/** Who allocated a Context ID. */
internal enum class ContextBy { Us, Peer }

/** Whether the peer said that it keeps a Context ID. */
internal enum class ContextStanding { Offered, Agreed }

internal class RelayContext<P>(
    val id: Long,
    val by: ContextBy,
    val standing: ContextStanding,
    val of: ContextOf<P>,
)

/** Whom a peer's capsule names. */
internal sealed interface Met<out P> {
    class Known<P>(
        val peer: P,
    ) : Met<P>

    /** Nobody this end has to do with. */
    data object Nobody : Met<Nothing>
}

/** What a change of the table came to. */
internal sealed interface Heard<out P> {
    data object Fine : Heard<Nothing>

    /** The capsule broke the rule [fault] names. */
    class Malformed(
        val fault: UdpRelayCapsuleFault,
    ) : Heard<Nothing>

    /** [context] was open, and the peer closed it. */
    class Closed<P>(
        val context: RelayContext<P>,
    ) : Heard<P>

    /** Nothing changed: the peer does not read what is said to it, and no more is kept for it. */
    data object Unread : Heard<Nothing>
}

/**
 * The Context IDs of one relay, at the end [role] (draft-ietf-masque-connect-udp-listen-16 section 3): which are open, whom each stands for,
 * and what is still to be said to the peer about them. Both are one state, so the peer is told in the order things happened. Any thread calls;
 * looking one up for a datagram allocates nothing.
 *
 * At most [most] stand for one peer each, whoever offered them, and at most [mostUnsaid] capsules wait to be written.
 */
internal class RelayContexts<P : RelayPeer>(
    private val role: H3Role,
    private val quarterId: Long,
    private val most: Int,
) {
    /**
     * The capsules that wait for the peer to read: one for each context it may open at once, and past them the stream is given up (section 9).
     * [offer] keeps the room in which each open context can be closed: how many senders fall silent at once is nothing the peer did.
     */
    val mostUnsaid: Int = most + SPARE_UNSAID

    private class Now<P>(
        val open: List<RelayContext<P>>,
        /** The next Context ID this end allocates. */
        val next: Long,
        /** The peer's that are over, the last [MOST_OVER] of them: none of them may come again. */
        val over: List<Long>,
        val unsaid: List<RelayCapsule>,
    )

    private val now = AtomicReference(Now<P>(emptyList(), if (role == H3Role.Client) 2L else 1L, emptyList(), emptyList()))

    /** Something was added to what is unsaid. */
    private val more = Channel<Unit>(Channel.CONFLATED)

    /** Whether whoever writes to the address can be told apart, and so let in: the client opened a context in which each datagram names its peer. */
    val takesAnyone: Boolean get() = now.load().open.any { it.of === ContextOf.EachNamesIts }

    /** How many are open. */
    val size: Int get() = now.load().open.size

    /** [one] on the peer that [id] stands for, [each] when every datagram in it names its own, or [none] when it is not open. */
    inline fun <R> of(
        id: Long,
        one: (P) -> R,
        each: () -> R,
        none: () -> R,
    ): R {
        val open = openNow()
        for (i in open.indices) {
            if (open[i].id != id) continue
            return when (val of = open[i].of) {
                is ContextOf.One -> one(of.peer)
                ContextOf.EachNamesIts -> each()
            }
        }
        return none()
    }

    /** [through] on what goes in front of a payload of [peer]'s, or [none] when no context can carry it. */
    inline fun <R> wayTo(
        peer: RelayPeer,
        through: (SessionPrefixed<ReadBuffer>) -> R,
        none: () -> R,
    ): R {
        val open = openNow()
        // Its own once agreed; else the one that names it, which arrives whatever overtakes the offer; else its own, which may be too early.
        for (i in open.indices) {
            val of = open[i].of
            if (of is ContextOf.One && open[i].standing == ContextStanding.Agreed && of.peer.key == peer.key) return through(of.prefixed)
        }
        for (i in open.indices) if (open[i].of === ContextOf.EachNamesIts) return through(peer.naming(open[i].id))
        for (i in open.indices) {
            val of = open[i].of
            if (of is ContextOf.One && of.peer.key == peer.key) return through(of.prefixed)
        }
        return none()
    }

    internal fun openNow(): List<RelayContext<P>> = now.load().open

    /** The client asks for the context in which each datagram names its peer: first of all, and once. */
    fun openForAnyone(): Heard<P> =
        change { seen ->
            val mine = RelayContext<P>(seen.next, ContextBy.Us, ContextStanding.Offered, ContextOf.EachNamesIts)
            Step(
                seen.open + mine,
                seen.next + 2,
                seen.over,
                listOf(RelayCapsule.Assign(id = mine.id, meaning = ContextMeaning.EachNamesIts)),
            )
        }

    /**
     * Offers [peer] a context of its own, unless it has one or there are [most]. A proxy offers none while the client takes nobody new
     * (section 3.1), and nobody offers one while that would take the room to say that others are over: it only saves octets.
     */
    fun offer(peer: P): Heard<P> =
        change { seen ->
            val mayNot = role == H3Role.Server && seen.open.none { it.of === ContextOf.EachNamesIts }
            if (mayNot || seen.open.toOne(peer.key).isNotEmpty() || seen.isFull() || seen.unsaid.size + seen.ones() + 2 > mostUnsaid) {
                return@change Step.nothing(seen.open, seen.next, seen.over)
            }
            val mine = RelayContext(seen.next, ContextBy.Us, ContextStanding.Offered, one(seen.next, peer))
            val said = RelayCapsule.Assign(id = mine.id, meaning = ContextMeaning.One(peer.address))
            Step(seen.open + mine, seen.next + 2, seen.over, listOf(said))
        }

    /** [peer] is known no more: its context, if it has one, is over. */
    fun forget(peer: RelayPeer): Heard<P> =
        change { seen ->
            val gone = seen.open.toOne(peer.key)
            val over = gone.filter { it.by == ContextBy.Peer }.map { it.id }
            Step(seen.open - gone.toSet(), seen.next, seen.over + over, gone.map { RelayCapsule.Close(id = it.id) })
        }

    /** The peer said [capsule]; [meet] answers whom an address is, without changing anything. */
    fun heard(
        capsule: RelayCapsule,
        meet: (SocketAddress) -> Met<P>,
    ): Heard<P> =
        when (capsule) {
            is RelayCapsule.Assign ->
                when (val meaning = capsule.meaning) {
                    ContextMeaning.EachNamesIts -> assignedForAnyone(capsule.id)
                    is ContextMeaning.One -> assigned(capsule.id, meaning.peer, meet(meaning.peer))
                }
            is RelayCapsule.Ack -> agreed(capsule.id)
            is RelayCapsule.Close -> closed(capsule.id)
        }

    private fun assignedForAnyone(id: Long): Heard<P> {
        // Only the client may ask for it (section 4).
        if (role == H3Role.Client) return Heard.Malformed(UdpRelayCapsuleFault.UncompressedByProxy)
        return change { seen ->
            when (val usable = seen.usable(id)) {
                is Heard.Malformed -> return usable
                else -> Unit
            }
            if (seen.open.any { it.of === ContextOf.EachNamesIts }) return Heard.Malformed(UdpRelayCapsuleFault.SecondUncompressed)
            val theirs = RelayContext<P>(id, ContextBy.Peer, ContextStanding.Agreed, ContextOf.EachNamesIts)
            Step(seen.open + theirs, seen.next, seen.over, listOf(RelayCapsule.Ack(id = id)))
        }
    }

    private fun assigned(
        id: Long,
        address: SocketAddress,
        met: Met<P>,
    ): Heard<P> {
        val key = RelayPeer.keyOf(address)
        return change { seen ->
            when (val usable = seen.usable(id)) {
                is Heard.Malformed -> return usable
                else -> Unit
            }
            val same = seen.open.toOne(key)
            if (same.any { it.by == ContextBy.Peer }) return Heard.Malformed(UdpRelayCapsuleFault.AddressTaken)
            val refused = Step(seen.open, seen.next, seen.over + id, listOf<RelayCapsule>(RelayCapsule.Close(id = id)))
            when (met) {
                Met.Nobody -> refused
                is Met.Known ->
                    // Both offered at once: the proxy's goes (section 3.1), whichever end this is.
                    if (same.isEmpty() && seen.isFull() || same.isNotEmpty() && role == H3Role.Client) {
                        refused
                    } else {
                        val theirs = RelayContext(id, ContextBy.Peer, ContextStanding.Agreed, one(id, met.peer))
                        val said = same.map { RelayCapsule.Close(id = it.id) } + RelayCapsule.Ack(id = id)
                        Step(seen.open - same.toSet() + theirs, seen.next, seen.over, said)
                    }
            }
        }
    }

    private fun agreed(id: Long): Heard<P> =
        change { seen ->
            // One that is over crossed our close; one we never allocated was never offered.
            if (!isOurs(id) || id >= seen.next) return Heard.Malformed(UdpRelayCapsuleFault.AckNeverAsked)
            val open = seen.open.map { if (it.id == id) RelayContext(id, it.by, ContextStanding.Agreed, it.of) else it }
            Step.nothing(open, seen.next, seen.over)
        }

    private fun closed(id: Long): Heard<P> {
        if (id == 0L) return Heard.Malformed(UdpRelayCapsuleFault.ContextZero)
        while (true) {
            val seen = now.load()
            // One that is not open crossed our own close of it.
            val gone = seen.open.firstOrNull { it.id == id } ?: return Heard.Fine
            val over = if (gone.by == ContextBy.Peer) (seen.over + id).takeLast(MOST_OVER) else seen.over
            if (now.compareAndSet(seen, Now(seen.open - gone, seen.next, over, seen.unsaid))) return Heard.Closed(gone)
        }
    }

    /** The next capsule to be written, taken by the one writer; [none] when everything is said. */
    inline fun <R> takeUnsaid(
        next: (RelayCapsule) -> R,
        none: () -> R,
    ): R {
        while (true) {
            val unsaid = unsaidNow()
            if (unsaid.isEmpty()) return none()
            if (tookFirst(unsaid)) return next(unsaid[0])
        }
    }

    internal fun unsaidNow(): List<RelayCapsule> = now.load().unsaid

    internal fun tookFirst(unsaid: List<RelayCapsule>): Boolean {
        val seen = now.load()
        return seen.unsaid === unsaid && now.compareAndSet(seen, Now(seen.open, seen.next, seen.over, unsaid.drop(1)))
    }

    /** Writes what is unsaid on [stream], each capsule whole, as the peer makes room for it. Answers how the relay is over when that fails. */
    suspend fun sayOn(stream: QuicSendSeam): TunnelOver {
        while (true) {
            val written =
                takeUnsaid({ stream.writeValue(it, CapsuleInData) }) {
                    more.receive()
                    StreamWrite.Written
                }
            when (written) {
                StreamWrite.Written -> Unit
                is Gone.PeerStopped -> return TunnelOver.peerReset(written.code)
                is Gone.ConnectionEnded -> return TunnelOver.connectionEnded(written.end)
                Gone.Finished, is Gone.DeadlinePassed, NotNow.SenderBusy, is NeverThis.TooLarge ->
                    return TunnelOver.weReset(Http3ErrorCode.REQUEST_CANCELLED)
            }
        }
    }

    private class Step<P>(
        val open: List<RelayContext<P>>,
        val next: Long,
        val over: List<Long>,
        val said: List<RelayCapsule>,
    ) {
        companion object {
            fun <P> nothing(
                open: List<RelayContext<P>>,
                next: Long,
                over: List<Long>,
            ) = Step(open, next, over, emptyList())
        }
    }

    private inline fun change(step: (Now<P>) -> Step<P>): Heard<P> {
        while (true) {
            val seen = now.load()
            val made = step(seen)
            if (seen.unsaid.size + made.said.size > mostUnsaid) return Heard.Unread
            val after = Now(made.open, made.next, made.over.takeLast(MOST_OVER), seen.unsaid + made.said)
            if (!now.compareAndSet(seen, after)) continue
            if (made.said.isNotEmpty()) more.trySend(Unit)
            return Heard.Fine
        }
    }

    private fun one(
        id: Long,
        peer: P,
    ) = ContextOf.One(peer, SessionPrefixed(quarterId, InContext(id)))

    /** Clients allocate even ids and proxies odd ones (RFC 9298 section 4). */
    private fun isOurs(id: Long): Boolean = id != 0L && (id % 2 == 0L) == (role == H3Role.Client)

    /** Whether the peer may assign [id] now. */
    private fun Now<P>.usable(id: Long): Heard<Nothing> =
        when {
            id == 0L -> Heard.Malformed(UdpRelayCapsuleFault.ContextZero)
            isOurs(id) -> Heard.Malformed(UdpRelayCapsuleFault.WrongEnd)
            id in over || open.any { it.id == id } -> Heard.Malformed(UdpRelayCapsuleFault.Repeated)
            else -> Heard.Fine
        }

    private fun Now<P>.isFull(): Boolean = ones() >= most

    /** How many are open that stand for one peer. */
    private fun Now<P>.ones(): Int = open.count { it.of is ContextOf.One }

    private fun List<RelayContext<P>>.toOne(key: PeerKey): List<RelayContext<P>> =
        filter {
            val of = it.of
            of is ContextOf.One && of.peer.key == key
        }

    private companion object {
        const val SPARE_UNSAID = 16
        const val MOST_OVER = 64
    }
}
