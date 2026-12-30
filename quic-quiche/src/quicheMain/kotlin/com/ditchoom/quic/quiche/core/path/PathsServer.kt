@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.QuicConnStats
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.ReplySource
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.life.PeerAddress
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.life.RetiredId
import com.ditchoom.quic.quiche.core.life.SpareId
import com.ditchoom.quic.quiche.core.udp.SockAddr
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.decodePeerKey
import com.ditchoom.quic.quiche.encodeToNative
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * One address a server's peer sent from: as the socket reported it ([from]), as quiche reads it ([key]), the receive
 * info quiche is handed with its datagrams, and the target its replies go to, from the server's own address.
 */
@Confined
internal class PeerAddr(
    val from: PeerKey,
    val key: PeerKey,
    val recvInfo: QuicheRecvInfo,
    to: Outgoing.To,
    private val at: SockAddr,
    val sockAddr: Made,
    standing: PathStanding,
) {
    val info = RecvFrom(recvInfo)

    /** Where replies to this address go: by the socket its latest datagram arrived on, the most specific one it has. */
    var to: Outgoing.To = to
        private set

    /** The socket it arrived on before, kept so a path that moves between two sockets allocates nothing. */
    private var before: Outgoing.To = to

    /** A datagram from this address arrived on the socket [on] names; whether its replies leave by another one now. */
    fun arrivedOn(on: SocketTicket): Boolean {
        if (to.socket == on) return false
        val next = if (before.socket == on) before else Outgoing.To(to.target, on)
        before = to
        to = next
        return true
    }

    /** What quiche held of the path when [stands] last asked. */
    var standing = standing
        private set

    /** Asks quiche again what it holds of the path to this address, from the server's own at [local]. */
    fun stands(
        q: QuicheConnRef,
        local: SockAddr,
    ): PathStanding {
        val state = q.api.connPathState(q.handle, local.address, local.length, at.address, at.length)
        standing = PathStanding.of(state)
        return standing
    }
}

/** What a datagram's source address is told to quiche with. */
internal class RecvFrom(
    val recvInfo: QuicheRecvInfo,
)

/** The address of the last datagram that came from none quiche has a path for. */
internal sealed interface Stranger {
    data object None : Stranger

    class Of(
        val peer: PeerAddr,
    ) : Stranger
}

/** Whether quiche's paths may stand otherwise than when they were last asked. */
internal enum class Standings {
    Known,

    /** The peer's address changed, or one is under validation. */
    MayDiffer,
}

/** What became of the datagram quiche has just read. */
internal enum class Followed {
    /** Its address is one quiche has a path for, or needs none. */
    Yes,

    /** Quiche had no room for another path. */
    NoRoom,
}

/** How many new ids the loop should route and hand this connection; any thread reads it, the thread inside sets it. */
@Published
internal class IdsWanted {
    private val wanted = AtomicInt(0)

    fun want(count: Int) = wanted.store(count)

    /** The loop takes what is wanted, once. */
    fun take(): Int = if (wanted.load() == 0) 0 else wanted.exchange(0)
}

/** The ids a peer retired and the loop has not yet unrouted: the thread inside adds them, the loop takes them. */
@Published
internal class IdsRetired {
    private val held = AtomicReference<List<RetiredId>>(emptyList())

    fun add(ids: List<RetiredId>) {
        while (true) {
            val seen = held.load()
            if (held.compareAndSet(seen, seen + ids)) return
        }
    }

    /** The loop takes what is held, once. */
    fun take(): List<RetiredId> = if (held.load().isEmpty()) emptyList() else held.exchange(emptyList())
}

/** What a server gives its peer for paths to come. */
private sealed interface ServerAhead {
    /** Nothing: the connection has one path at a time. */
    data object OnePath : ServerAhead

    /** Ids for each path the client may open, as [ids] says. */
    class Several(
        val ids: IdsAhead,
    ) : ServerAhead
}

/**
 * A server connection's paths: quiche follows a peer that moves (RFC 9000 §9), and this tells it where each datagram
 * came from and sends each reply where quiche addresses it, always from the server's own address. It keeps one address for each
 * path quiche holds, and what it knows of one is what quiche says of its path ([PathStanding]). While quiche
 * validates a new peer address its datagrams are at most 1200 bytes. Each peer address's replies leave by the socket its
 * first datagram arrived on: the [arrival] one for the first. The loop routes the ids the peer may move with
 * ([IdsWanted]) before this connection hands them to quiche ([issue]). Inside the connection only.
 */
@Confined
internal class ServerPaths(
    private val q: QuicheConnRef,
    private val first: SinglePath,
    peerKey: PeerKey,
    private val localKey: PeerKey,
    arrival: SocketTicket,
    private val factory: BufferFactory,
    private val ids: IdIssuer,
    val wanted: IdsWanted,
    val retired: IdsRetired,
    private val free: (QuicheRecvInfo, Made) -> Unit,
) {
    private var fixed = Sorting.Fixed(Outgoing.To(first.target, arrival))

    /** The sorting of each socket the lone peer address has arrived on: its first, and the last other one. */
    private var fixedBefore = fixed
    private val peers = ArrayList<PeerAddr>(1)

    /** The address of the handshake: it answers for itself until the client is on another. */
    private val opened =
        PeerAddr(
            peerKey,
            q.api.decodePeerKey(first.peer.address),
            first.recvInfo,
            fixed.to,
            first.peer,
            Made.ByEdge,
            PathStanding.Validated,
        )
    private var events: EventMemory = EventMemory.None
    private val retiredIds = RetiredReader(factory)
    private var ahead: ServerAhead = ServerAhead.OnePath

    /** Kept while its datagrams go on without a path, so that they share one receive info. */
    private var stranger: Stranger = Stranger.None

    /** The address the last datagram came from, and the one quiche last wrote to. */
    private var latest = opened
    private var replying = opened

    private var standings = Standings.Known

    /** The datagrams the peer sent here in all, and how many it had when the ids it retired were last looked for. */
    private var arrived = 0L
    private var lookedAt = 0L

    init {
        peers.add(opened)
    }

    val sendInfo get() = first.sendInfo

    fun read(): PathRead = first.read()

    fun stats(): QuicStatsRead = first.stats(ServerPlaces)

    fun counters(): QuicConnStats = first.counters()

    /**
     * What quiche is told about a datagram that came from [from] on the socket [on] names, whose replies leave by that socket.
     * [fed] follows, once quiche has read the datagram.
     */
    fun recvInfo(
        from: PeerKey,
        on: SocketTicket,
    ): RecvFrom {
        arrived++
        for (i in peers.indices) if (peers[i].from == from) return from(peers[i], on)
        return from(strange(from, on), on)
    }

    private fun from(
        peer: PeerAddr,
        on: SocketTicket,
    ): RecvFrom {
        if (peer !== latest) standings = Standings.MayDiffer
        latest = peer
        if (peer.arrivedOn(on) && peer === opened && peers.size == 1) refix(peer.to)
        return peer.info
    }

    /** The stranger at [from]: the one already here, or a new one in its place. */
    private fun strange(
        from: PeerKey,
        on: SocketTicket,
    ): PeerAddr {
        when (val was = stranger) {
            is Stranger.Of -> if (was.peer.from == from) return was.peer
            is Stranger.None -> Unit
        }
        val made = from.encodeToNative(factory)
        val at = SockAddr(made.address, made.length)
        val recvInfo = q.api.recvInfoNew(at.address, at.length, first.local.address, first.local.length)
        val target = Outgoing.To(SendTarget.ServerReply(to = from, from = ReplySource.Recorded(localKey)), on)
        val peer = PeerAddr(from, q.api.decodePeerKey(at.address), recvInfo, target, at, Made.Here(made), PathStanding.NoPath)
        estrange(peer)
        return peer
    }

    /** Quiche read the datagram [recvInfo] was asked for: a stranger it now has a path for is one of the peer's addresses. */
    fun fed(): Followed {
        val peer = latest
        if (peer.standing != PathStanding.NoPath && peer.standing != PathStanding.NoRoom) return Followed.Yes
        return when (peer.stands(q, first.local)) {
            PathStanding.NoPath -> Followed.Yes
            PathStanding.NoRoom -> Followed.NoRoom
            PathStanding.Failed, PathStanding.Validating, PathStanding.Validated -> {
                follow(peer)
                Followed.Yes
            }
        }
    }

    /** Quiche made a path for the stranger [peer], and may have let one go for it. */
    private fun follow(peer: PeerAddr) {
        stranger = Stranger.None
        ask()
        peers.add(peer)
        standings = Standings.MayDiffer
        wantIds()
    }

    /**
     * Asks quiche how each path stands. An address without one is none of the peer's: the latest is the stranger again, another goes.
     * On a server quiche lets a path go only to make room for a new one (`make_room_for_new_path`), whose datagram [fed] follows at once;
     * this holds for one let go at any other time too.
     */
    private fun ask() {
        for (i in peers.indices.reversed()) {
            val peer = peers[i]
            when (peer.stands(q, first.local)) {
                PathStanding.NoPath, PathStanding.NoRoom -> {
                    peers.removeAt(i)
                    if (peer === latest) estrange(peer) else free(peer.recvInfo, peer.sockAddr)
                }
                PathStanding.Failed, PathStanding.Validating, PathStanding.Validated -> Unit
            }
        }
    }

    /** [peer] is the stranger now, in the place of the one there was. */
    private fun estrange(peer: PeerAddr) {
        when (val was = stranger) {
            is Stranger.Of -> free(was.peer.recvInfo, was.peer.sockAddr)
            is Stranger.None -> Unit
        }
        stranger = Stranger.Of(peer)
    }

    /** The lone peer address's replies leave by [to] now. */
    private fun refix(to: Outgoing.To) {
        val next = if (fixedBefore.to === to) fixedBefore else Sorting.Fixed(to)
        fixedBefore = fixed
        fixed = next
    }

    fun window(full: Window): Window = if (validating()) full.whileValidating() else full

    fun sorting(): Sorting = if (peers.size == 1 && peers[0] === opened) fixed else Sorting.ByAddress

    /** Where a datagram quiche wrote to the address at [to] goes. */
    fun outgoing(to: Long): Outgoing {
        for (i in peers.indices) {
            if (!q.addressIs(to, peers[i].key)) continue
            replying = peers[i]
            return replying.to
        }
        return Outgoing.Dropped
    }

    /** The connection is established: the loop is asked for the ids a peer that moves needs, and for those of the paths to come where both ends hold several. */
    fun established() {
        ahead =
            when (q.agreed()) {
                Agreed.OnePath -> ServerAhead.OnePath
                Agreed.Several -> ServerAhead.Several(IdsAhead(q)).also { answerWhereAsked() }
            }
        wantIds()
    }

    /**
     * This server answers a request on the path it came from, while that one works. It is said here and nowhere else: without it quiche answers
     * on the path that carries, which follows the client's word on its paths.
     */
    private fun answerWhereAsked() {
        q.api.connAnswerWhereAsked(q.handle)
    }

    /** The loop is asked for as many ids as the peer takes now, of path 0 and of each path to come. */
    private fun wantIds() {
        var count = q.api.connScidsLeft(q.handle).toInt()
        when (val now = ahead) {
            is ServerAhead.OnePath -> Unit
            is ServerAhead.Several -> now.ids.wanted { count++ }
        }
        wanted.want(count)
    }

    /** Hands quiche the ids the loop routed to this connection: path 0 has its share first. */
    fun issue(spare: List<SpareId>) {
        val given =
            when (val now = ahead) {
                is ServerAhead.OnePath -> 0
                is ServerAhead.Several -> issueAhead(spare, now)
            }
        for (i in given until spare.size) ids.issue(q, spare[i])
    }

    /** Answers how many of [spare] went to the paths to come: those that path 0 has no room for. */
    private fun issueAhead(
        spare: List<SpareId>,
        several: ServerAhead.Several,
    ): Int {
        val most = spare.size - q.api.connScidsLeft(q.handle).toInt()
        var given = 0
        several.ids.wanted { path -> if (given < most) ids.issueOn(q, path, spare[given++]) }
        return given
    }

    /** The peer used an id or ended a path, as far as a datagram can say: it may open as many paths as before, with ids for them. */
    private fun followAhead() {
        when (val now = ahead) {
            is ServerAhead.OnePath -> Unit
            is ServerAhead.Several -> {
                // Asked once for each path: ids asked for twice would be routed for nothing.
                val limit = now.ids.limit()
                if (limit != now.ids.suppliedTo) {
                    now.ids.suppliedUpTo(limit)
                    wantIds()
                }
            }
        }
    }

    /**
     * Reads the ids the peer retired, for the loop to stop routing, once datagrams arrived since the last look (a
     * RETIRE_CONNECTION_ID comes in one), and how quiche's paths stand while that may have changed.
     */
    fun step() {
        val news = arrived != lookedAt
        val gone = if (news) retiredIds.read(q).also { lookedAt = arrived } else emptyList()
        if (gone.isNotEmpty()) {
            retired.add(gone)
            // What the peer let go quiche may issue again: the loop routes new ids before they are handed over.
            wantIds()
        }
        if (news) followAhead()
        when (standings) {
            Standings.MayDiffer -> settle()
            Standings.Known -> Unit
        }
    }

    private fun settle() {
        ask()
        // A path that failed is validated afresh once the peer goes on sending from it.
        standings = if (validating() || latest.standing == PathStanding.Failed) Standings.MayDiffer else Standings.Known
        // The events say no more than the paths do; read, they do not pile up.
        when (val taken = scratch()) {
            is EventsTaken.Taken -> while (taken.scratch.next(q) is EventNext.Event) Unit
            is EventsTaken.NotNative -> Unit
        }
    }

    /** Hands [each] every peer address's receive info and who made its sockaddr, and frees the paths' own memory. */
    fun made(each: (QuicheRecvInfo, Made) -> Unit) {
        for (peer in peers) each(peer.recvInfo, peer.sockAddr)
        when (val left = stranger) {
            is Stranger.Of -> each(left.peer.recvInfo, left.peer.sockAddr)
            is Stranger.None -> Unit
        }
        when (val held = events) {
            is EventMemory.Held -> held.scratch.free()
            is EventMemory.None -> Unit
        }
        ids.free()
        retiredIds.free()
    }

    /** Whether the address quiche last wrote to is validated (RFC 9000 §8.1, §9.3). */
    fun address(): PeerAddress =
        when (replying.standing) {
            PathStanding.Validated -> PeerAddress.Validated
            PathStanding.NoPath, PathStanding.NoRoom, PathStanding.Failed, PathStanding.Validating -> PeerAddress.Unvalidated
        }

    private fun validating(): Boolean {
        // One address is one path, and nothing beside it to validate.
        if (peers.size == 1) return false
        for (i in peers.indices) if (peers[i].standing == PathStanding.Validating) return true
        return false
    }

    private fun scratch(): EventsTaken =
        when (val held = events) {
            is EventMemory.Held -> EventsTaken.Taken(held.scratch)
            is EventMemory.None ->
                EventScratch.of(factory).also { taken ->
                    when (taken) {
                        is EventsTaken.Taken -> events = EventMemory.Held(taken.scratch)
                        is EventsTaken.NotNative -> Unit
                    }
                }
        }
}
