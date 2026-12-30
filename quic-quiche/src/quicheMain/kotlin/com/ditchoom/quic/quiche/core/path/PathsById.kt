@file:Suppress("ktlint:standard:filename") // rule Q names the file path/Paths*: what is asked of quiche of several paths is asked here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.quiche.CarryOrder
import com.ditchoom.quic.quiche.MultipathId
import com.ditchoom.quic.quiche.PATH_ROW_BYTES
import com.ditchoom.quic.quiche.PathFlags
import com.ditchoom.quic.quiche.PathRows
import com.ditchoom.quic.quiche.PathWish
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.NativeBytes

/** Whether this connection's ends agreed on several paths (RFC 10069), as quiche holds it. */
internal fun QuicheConnRef.agreed(): Agreed = api.connMaxPathId(handle).fold({ Agreed.Several }, { Agreed.OnePath })

/** What [PathTable.of] answers. */
internal sealed interface TableMade {
    class Made(
        val table: PathTable,
    ) : TableMade

    /** The factory made memory without an address. */
    data object NotNative : TableMade
}

/** The open paths of a connection as quiche holds them, read into memory that is the connection's own: nothing is kept but the last reading. */
@Confined
internal class PathTable private constructor(
    private val q: QuicheConnRef,
    private val bytes: NativeBytes,
) {
    private val rows = PathRows(bytes)

    private var count = 0

    /** Reads quiche's paths now. */
    fun read() {
        count = q.api.connPaths(q.handle, bytes.address, MOST_ROWS)
    }

    /** What quiche last said of [path], or [gone] where it holds no such path. */
    inline fun <R> of(
        path: MultipathId,
        gone: () -> R,
        open: (PathFlags) -> R,
    ): R {
        for (row in 0 until count) if (rows.id(row) == path) return open(rows.flags(row))
        return gone()
    }

    /** The path that carries. */
    fun carrying(): MultipathId {
        for (row in 0 until count) if (rows.flags(row).carries) return rows.id(row)
        return MultipathId.First
    }

    fun free() = bytes.free()

    companion object {
        /** As many as an endpoint of ours holds, late ones included. */
        private const val MOST_ROWS = 8

        fun of(
            q: QuicheConnRef,
            factory: BufferFactory,
        ): TableMade =
            when (val made = NativeBytes.of(factory.allocate((MOST_ROWS * PATH_ROW_BYTES).bytes))) {
                is Addressed.Native -> TableMade.Made(PathTable(q, made.bytes))
                is Addressed.NotAddressable -> TableMade.NotNative
            }
    }
}

/**
 * The ids an endpoint gives its peer for paths to come: both ends have to have given one before the client can open a path (RFC 10069
 * section 3). Path 0's are given as without multipath.
 */
@Confined
internal class IdsAhead(
    private val q: QuicheConnRef,
) {
    /** How many ids the peer takes for a path that has none yet: read from the first path to come, once the ends allow one. None before. */
    private var most = 0L

    /** The largest path id a server's loop was asked for ids of. */
    var suppliedTo = limit()
        private set

    fun suppliedUpTo(limit: Int) {
        suppliedTo = limit
    }

    /** The largest path id both ends allow. */
    fun limit(): Int = q.api.connMaxPathId(q.handle).fold({ it.value }, { 0 })

    /** Hands [each] the path that wants an id, as often as it wants one. */
    inline fun wanted(each: (MultipathId) -> Unit) {
        val limit = limit()
        if (most == 0L && limit > 0) most = q.api.connScidsLeftOnPath(q.handle, FIRST_TO_COME)
        for (id in FIRST_TO_COME.value..limit) {
            val path = MultipathId(id)
            repeat(missing(path)) { each(path) }
        }
    }

    private fun missing(path: MultipathId): Int {
        val left = q.api.connScidsLeftOnPath(q.handle, path)
        return (left - (most - IDS_EACH)).coerceIn(0L, IDS_EACH).toInt()
    }

    companion object {
        /** The lowest id of a path that is not the handshake's. */
        val FIRST_TO_COME = MultipathId(1)

        /** One the path is opened with, and one for a new address of it. */
        const val IDS_EACH = 2L
    }
}

/**
 * How many paths beside the handshake's the ends allow each other: the one beside the carrying one, and three tries for the next, each of which
 * uses up its id, while the peer hears nothing and so cannot allow more. quiche allows another for each that is gone.
 */
internal const val PATHS_AHEAD = 4

/**
 * A client's paths by their ids: what [ClientPaths] asks of quiche in the place of a probe, a migration and a retired id, once both ends hold
 * several paths. quiche keeps how each stands; here is only which of the client's ends an id belongs to.
 */
@Confined
internal class PathsById(
    private val q: QuicheConnRef,
    private val peer: TowardPeer,
    private val own: OwnIds,
    private val table: PathTable,
    first: PathEnd,
) {
    /** One of the client's paths: opened from [end] as [path]. */
    private class Opened(
        val end: PathEnd,
        val path: MultipathId,
    )

    private val opened = ArrayList<Opened>(2).also { it += Opened(first, MultipathId.First) }

    /** Paths given up that quiche would not let go of yet: the one that took their place was not proven. */
    private val owed = ArrayList<MultipathId>(1)
    private val ahead = IdsAhead(q)
    private var lookedAt = 0L

    /** The largest id a path was opened with: an id is used up whether or not its path is still open. */
    private var used = MultipathId.First

    init {
        // quiche would choose the fastest path by itself: which one carries is the machine's to say from here.
        q.api.connCarryOnPath(q.handle, CarryOrder.on(MultipathId.First))
        read()
        supply()
    }

    private fun read() = table.read()

    /**
     * Asks the path from [at] one question. One that is not open yet is opened, and so is one that ended, with another id. A path that did not
     * answer is not among quiche's rows, and is still the one to ask: its id is not used up while no other answers. Where the peer allows no
     * other path, or gave no id for one, the path that carries is asked whether it can go there, as on a connection of one path: not for a
     * path opened ahead, which is to stay beside it.
     */
    fun ask(
        at: LocalAddr,
        need: Need,
    ): PathAnswer {
        read()
        return ofEnd(at.end, { path ->
            if (table.of(path, { false }) { it.proven }) return PathAnswer.Done
            when (val asked = peer.probe(at)) {
                is PathAnswer.Done -> asked
                is PathAnswer.Refused -> {
                    forget(path)
                    open(at, need)
                }
            }
        }) { open(at, need) }
    }

    private fun open(
        at: LocalAddr,
        need: Need,
    ): PathAnswer =
        peer.open(at).fold(
            { path ->
                opened += Opened(at.end, path)
                if (path.value > used.value) used = path
                PathAnswer.Done
            },
            { refused ->
                when (need) {
                    Need.Ahead -> PathAnswer.Refused(refused)
                    Need.Required, Need.Optional, Need.Prompt, Need.Better -> peer.probe(at)
                }
            },
        )

    private fun forget(path: MultipathId) {
        opened.removeAll { it.path == path }
    }

    /** The path from [at] carries, and the peer may use it as any other. Without one of its own, the path that carries goes there. */
    fun carry(at: LocalAddr): PathAnswer =
        ofEnd(at.end, { path ->
            val refused = q.api.connCarryOnPath(q.handle, CarryOrder.on(path))
            read()
            if (refused < 0) {
                PathAnswer.Refused(refused)
            } else {
                table.of(path, { }) { if (it.backup) q.api.connSetPathWish(q.handle, path, PathWish.Available) }
                PathAnswer.Done
            }
        }) { goThere(at) }

    /** The path that carries leaves its end for [at], and keeps its id. */
    private fun goThere(at: LocalAddr): PathAnswer {
        read()
        val carrying = table.carrying()
        val moved = peer.migrate(at)
        when (moved) {
            is PathAnswer.Done -> {
                forget(carrying)
                opened += Opened(at.end, carrying)
            }
            is PathAnswer.Refused -> Unit
        }
        return moved
    }

    fun keep(end: PathEnd) = ofEnd(end, { q.api.connSetPathWish(q.handle, it, PathWish.Backup).let { } }) { }

    /**
     * The path from [at] is abandoned: quiche tells the peer, and sends again on the one that carries what was not acknowledged. An end that is no
     * path's was asked by the path that carries, or left by it: its id goes back to the peer.
     */
    fun abandon(at: LocalAddr) =
        ofEnd(at.end, { path ->
            forget(path)
            read()
            table.of(path, { }) { if (q.api.connAbandonPath(q.handle, path, NO_ERROR) < 0) owed += path }
        }) { peer.retire(at) }

    fun standing(end: PathEnd): EndStanding {
        read()
        return ofEnd(end, { path ->
            table.of(path, { EndStanding.Gone }) {
                when {
                    !it.proven -> EndStanding.Unproven
                    it.silent -> EndStanding.Silent
                    else -> EndStanding.Works
                }
            }
        }) { EndStanding.Gone }
    }

    /** How many paths can still be opened: one for each id not used yet. */
    fun openable(): Long = (ahead.limit() - used.value).toLong()

    /** Whether the handshake's path carries: its ids are the only ones that can be pushed out. */
    fun firstCarries(): Boolean {
        read()
        return table.carrying() == MultipathId.First
    }

    /**
     * How many moves the paths allow now: one for each that can be opened, or else for each id the path that carries can go somewhere with; and
     * for a path that works beside that one as many as a silence keeps back for itself, since going there takes none.
     */
    fun spare(): Long {
        read()
        var spare = openable()
        if (spare == 0L) spare = q.api.connAvailableDcids(q.handle)
        for (i in opened.indices) {
            spare += table.of(opened[i].path, { 0L }) { if (it.proven && !it.silent && !it.carries) TAKES_NO_ID else 0L }
        }
        return spare
    }

    /** At a serve after datagrams arrived, [arrived] in all: ids for the paths to come, and what is still to be abandoned. */
    fun follow(arrived: Long) {
        if (arrived == lookedAt) return
        lookedAt = arrived
        read()
        for (i in owed.indices.reversed()) {
            val path = owed[i]
            val over = table.of(path, { true }) { q.api.connAbandonPath(q.handle, path, NO_ERROR) >= 0 }
            if (over) owed.removeAt(i)
        }
        supply()
    }

    fun supply() = ahead.wanted(own::issueOn)

    fun free() = table.free()

    private inline fun <R> ofEnd(
        end: PathEnd,
        known: (MultipathId) -> R,
        none: () -> R,
    ): R {
        for (i in opened.indices) if (opened[i].end.socket == end.socket) return known(opened[i].path)
        return none()
    }

    private companion object {
        const val NO_ERROR = 0L
        const val TAKES_NO_ID = 2L
    }
}
