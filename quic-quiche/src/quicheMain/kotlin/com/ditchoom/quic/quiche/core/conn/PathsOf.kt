package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.PathChange
import com.ditchoom.quic.PathFailure
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.life.PeerAddress
import com.ditchoom.quic.quiche.core.life.RetiredId
import com.ditchoom.quic.quiche.core.life.SpareId
import com.ditchoom.quic.quiche.core.path.Followed
import com.ditchoom.quic.quiche.core.path.OldPath
import com.ditchoom.quic.quiche.core.path.Outgoing
import com.ditchoom.quic.quiche.core.path.PathRead
import com.ditchoom.quic.quiche.core.path.PathStep
import com.ditchoom.quic.quiche.core.path.Rebind
import com.ditchoom.quic.quiche.core.path.RecvFrom
import com.ditchoom.quic.quiche.core.path.Sorting
import com.ditchoom.quic.quiche.core.path.Window
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.SocketTicket

// What every role's paths answer, asked the same way: each is one `when` over the slot.

/**
 * What quiche is told about a datagram that came from [from] on socket [on] at [now]; a client's path answered then.
 */
internal fun Paths.recvFrom(
    from: PathKey,
    now: Nanos,
    on: SocketTicket,
): RecvFrom =
    when (this) {
        is Paths.Client -> paths.recvFrom(on, now)
        is Paths.Server -> paths.recvInfo(from, on)
    }

/**
 * Hands quiche the datagram of [length] bytes at the start of [bytes] that came [from] on [on] at [now].
 */
internal fun ConnParts.feed(
    bytes: NativeBytes,
    length: Int,
    from: PathKey,
    now: Nanos,
    on: SocketTicket,
) {
    val info = slots.paths.recvFrom(from, now, on)
    slots.ack.received()
    life.heard()
    when (ingress.direct(bytes, length, info.recvInfo, flight)) {
        Fed.Taken -> Unit
        Fed.Refused -> quicheCloses()
    }
    when (slots.paths.fed()) {
        Followed.Yes -> Unit
        Followed.NoRoom -> ingress.noRoom()
    }
}

/** Quiche read the datagram [recvFrom] was asked for. */
private fun Paths.fed(): Followed =
    when (this) {
        is Paths.Client -> Followed.Yes.also { paths.fed() }
        is Paths.Server -> paths.fed()
    }

/**
 * Where a CONNECTION_CLOSE quiche wrote for a path no socket of ours holds goes instead: a client's socket reaches the
 * same peer from wherever it is now; a server has no socket for an address it does not know.
 */
internal fun Paths.closeRedirect(): Outgoing =
    when (this) {
        is Paths.Client -> paths.fromSocket()
        is Paths.Server -> Outgoing.Dropped
    }

/** Whether the path's far end reads validated: a client's path as its move reads it, a server's peer not on a new address. */
internal fun Paths.address(): PeerAddress =
    when (this) {
        is Paths.Client -> paths.address()
        is Paths.Server -> paths.address()
    }

/** Where a datagram quiche wrote for the path [address] names goes: a client's own address, a server's peer's. */
internal fun Paths.outgoing(address: Long): Outgoing =
    when (this) {
        is Paths.Client -> paths.outgoing(address)
        is Paths.Server -> paths.outgoing(address)
    }

internal fun Paths.sendInfo(): QuicheSendInfo =
    when (this) {
        is Paths.Client -> paths.opened.sendInfo
        is Paths.Server -> paths.sendInfo
    }

internal fun Paths.window(full: Window): Window =
    when (this) {
        is Paths.Client -> paths.window(full)
        is Paths.Server -> paths.window(full)
    }

internal fun Paths.sorting(): Sorting =
    when (this) {
        is Paths.Client -> paths.sorting()
        is Paths.Server -> paths.sorting()
    }

/** The statistics of the path the connection was opened on. */
internal fun Paths.read(): PathRead =
    when (this) {
        is Paths.Client -> paths.opened.read()
        is Paths.Server -> paths.read()
    }

/** The connection's statistics, read now. */
internal fun Paths.stats(): QuicStatsRead =
    when (this) {
        is Paths.Client -> paths.opened.stats()
        is Paths.Server -> paths.stats()
    }

/**
 * The connection is established: each role hands out, or asks the loop for, the ids a move needs; a client's watch
 * reads its baseline.
 */
internal fun Paths.established() =
    when (this) {
        is Paths.Client -> {
            paths.established()
            paths.silence.baseline()
        }
        is Paths.Server -> paths.established()
    }

/**
 * Inside, each serve: reads the paths' news. A client that just migrated has quiche send its probes on the new path
 * at once, so what the old path lost is resent now rather than at its next timer. A client's silence watch is served
 * first ([watchSilence]), after the probes a report is owed ([ReportProbes]).
 */
internal fun ConnParts.stepPaths(now: Nanos): PathStep {
    if (network.probes.due(now) == Probes.Leave) probeNow()
    return stepRole(now)
}

private fun ConnParts.stepRole(now: Nanos): PathStep =
    when (val paths = slots.paths) {
        is Paths.Client -> {
            watchSilence(now, paths.paths.silence)
            stepRebinds(now, paths.paths)
            val step = paths.paths.step(now, life.view(), gate())
            if (step != PathStep.Steady) slots.ack.mustWrite()
            when (step) {
                PathStep.Steady, PathStep.NoUsablePath -> Unit
                PathStep.ProbeFailed -> {
                    flight.path(now, PathMark.ProbeFailed)
                    sink.pathFailed(PathFailure.ValidationFailed)
                }
                PathStep.Abandoned -> {
                    flight.path(now, PathMark.Abandoned)
                    sink.pathFailed(PathFailure.Abandoned)
                }
                PathStep.Challenged -> flight.path(now, PathMark.Challenged)
                PathStep.Reprobed -> {
                    flight.path(now, PathMark.Reprobed)
                    timer.nudge()
                }
                PathStep.Migrated -> {
                    flight.path(now, PathMark.Migrated)
                    sink.pathChanged(PathChange.NetworkSwitched)
                    timer.nudge()
                }
            }
            step
        }
        is Paths.Server -> {
            paths.paths.step()
            PathStep.Steady
        }
    }

/**
 * Inside: the OS reports a usable network, another one or the same one back. Quiche sends its probes at once ([ReportProbes]), and a
 * client's unfinished move is followed afresh on it: the probes that failed before say nothing of this network.
 */
internal fun ConnParts.networkUsable(now: Nanos) {
    if (network.probes.reported(now) == Probes.Leave) probeNow()
    when (val paths = slots.paths) {
        is Paths.Client -> paths.paths.networkChanged(now).also { paths.paths.renewed(now, Rebind.Same) }
        is Paths.Server -> Unit
    }
}

/**
 * Inside: the OS said something of the network that names no other for the socket. It may be the sign that a silent path carries again, or a
 * stale one: the path that carries is probed at once ([ReportProbes]), and so is the one a client's
 * move is testing. A pinned connection has none of these.
 */
internal fun ConnParts.networkSpoke(now: Nanos) {
    if (network.probes.reported(now) == Probes.Leave) probeNow()
    when (val paths = slots.paths) {
        is Paths.Client -> paths.paths.networkSpoke(now)
        is Paths.Server -> Unit
    }
}

/** Inside: the connection sends its probes on the socket it has at once, whatever the network was reported to be. */
internal fun ConnParts.probeNow() {
    slots.ack.mustWrite()
    timer.nudge()
}

/**
 * Inside: the socket asked for on another network than the carrying socket's could not be opened, and the carrying socket
 * stays as it was: recorded, and probed at once. The report was a hint; only that socket's own failure or the idle timeout
 * end the connection.
 */
internal fun ConnParts.reopenKept(now: Nanos) {
    flight.path(now, PathMark.ReopenKept)
    probeNow()
}

/** Inside: what the connection knows of the path it carries on, before a report is taken ([ClientPaths.oldPath]). */
internal fun ConnParts.oldPath(): OldPath =
    when (val paths = slots.paths) {
        is Paths.Client -> paths.paths.oldPath(network.carrying())
        is Paths.Server -> OldPath.Answering
    }

/** Any thread: how many new ids the loop should route to a server connection; taken once. */
internal fun Paths.idsWanted(): Int =
    when (this) {
        is Paths.Client -> 0
        is Paths.Server -> paths.wanted.take()
    }

/** Any thread: the ids a server connection's peer retired, taken once; a client's peer retires none that are routed. */
internal fun Paths.idsRetired(): List<RetiredId> =
    when (this) {
        is Paths.Client -> emptyList()
        is Paths.Server -> paths.retired.take()
    }

/** Inside: the ids the loop routed to a server connection go to quiche. */
internal fun Paths.issue(spare: List<SpareId>) =
    when (this) {
        is Paths.Client -> Unit
        is Paths.Server -> paths.issue(spare)
    }

/**
 * Offers the wake times of the paths: a client whose move found no path is probed again when its retry falls due, and
 * its silence watch wakes for its probe and its verdicts while [readers] reads wait.
 */
internal fun Paths.offerWake(
    sink: WakeSink,
    readers: Int,
    life: Life,
) = when (this) {
    is Paths.Client -> {
        paths.offerWake(sink, life)
        paths.silence.offerWake(sink, readers)
        paths.rebinds.offerWake(sink)
    }
    is Paths.Server -> Unit
}

/** Whether a client's socket is moving, or a server's peer is on more than one address. */
internal enum class PathCalm { Settled, Moving }

internal fun Paths.calm(): PathCalm =
    when (this) {
        is Paths.Client ->
            when (paths.address()) {
                PeerAddress.Validated -> PathCalm.Settled
                PeerAddress.Unvalidated -> PathCalm.Moving
            }
        is Paths.Server ->
            when (paths.sorting()) {
                is Sorting.Fixed -> PathCalm.Settled
                is Sorting.ByAddress -> PathCalm.Moving
            }
    }
