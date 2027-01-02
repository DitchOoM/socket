package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Nanos
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.PathChange
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.QuicConnStats
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.PeerAddress
import com.ditchoom.quic.quiche.core.life.RetiredId
import com.ditchoom.quic.quiche.core.life.SpareId
import com.ditchoom.quic.quiche.core.path.Followed
import com.ditchoom.quic.quiche.core.path.NetworkStep
import com.ditchoom.quic.quiche.core.path.Outgoing
import com.ditchoom.quic.quiche.core.path.PathCommand
import com.ditchoom.quic.quiche.core.path.PathEvent
import com.ditchoom.quic.quiche.core.path.PathMark
import com.ditchoom.quic.quiche.core.path.PathOutcome
import com.ditchoom.quic.quiche.core.path.PathRead
import com.ditchoom.quic.quiche.core.path.Probes
import com.ditchoom.quic.quiche.core.path.Push
import com.ditchoom.quic.quiche.core.path.RecvFrom
import com.ditchoom.quic.quiche.core.path.ServerPaths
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
    from: PeerKey,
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
    from: PeerKey,
    now: Nanos,
    on: SocketTicket,
) {
    val info = slots.paths.recvFrom(from, now, on)
    slots.ack.received()
    life.heard()
    when (writerFor(bytes, length)) {
        DatagramWriter.TheHandshakesPeer -> read(bytes, length, info.recvInfo)
        DatagramWriter.Anybody -> life.hearsAnybody { read(bytes, length, info.recvInfo) }
    }
    when (slots.paths.fed()) {
        Followed.Yes -> Unit
        Followed.NoRoom -> ingress.noRoom()
    }
}

private fun ConnParts.read(
    bytes: NativeBytes,
    length: Int,
    info: QuicheRecvInfo,
) = when (ingress.direct(bytes, length, info, flight)) {
    Fed.Taken -> Unit
    Fed.Refused -> quicheCloses()
}

/** Who can have written the datagram, as far as this end asks: a server checks nobody, so its client's word never counts for more. */
private fun ConnParts.writerFor(
    bytes: NativeBytes,
    length: Int,
): DatagramWriter =
    when (role) {
        QuicRole.Client -> writerOf(bytes, length)
        QuicRole.Server -> DatagramWriter.TheHandshakesPeer
    }

/** Quiche read the datagram [recvFrom] was asked for. */
private fun Paths.fed(): Followed =
    when (this) {
        is Paths.Client -> Followed.Yes.also { paths.machine.read() }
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
        is Paths.Client -> paths.machine.address()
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
        is Paths.Client -> paths.machine.window(full)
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

/** The connection's statistics, read now; a client's socket that carries is on [network]. */
internal fun Paths.stats(network: NetworkId): QuicStatsRead =
    when (this) {
        is Paths.Client -> paths.stats(network)
        is Paths.Server -> paths.stats()
    }

/** The connection's counters, read now. */
internal fun Paths.counters(): QuicConnStats =
    when (this) {
        is Paths.Client -> paths.opened.counters()
        is Paths.Server -> paths.counters()
    }

/** What happened at [now] to the connection's paths: a client's machine decides, a server's paths follow the peer. */
internal fun ConnParts.on(
    now: Nanos,
    event: PathEvent,
): PathOutcome =
    when (val paths = slots.paths) {
        is Paths.Client -> paths.paths.machine.on(now, event, this)
        is Paths.Server -> followed(now, event, paths.paths)
    }

/** A server moves nothing: it takes its serve, its first ids and the system's word, and has no socket of its own to lose or gain. */
private fun ConnParts.followed(
    now: Nanos,
    event: PathEvent,
    paths: ServerPaths,
): PathOutcome {
    when (event) {
        is PathEvent.Served -> {
            if (network.probesDue(now) == Probes.Leave) probeNow()
            paths.step()
        }
        is PathEvent.Established -> paths.established()
        is PathEvent.Reported -> {
            flight.network(now, event.change)
            when (network.changed(event.change)) {
                NetworkStep.Nudge, NetworkStep.Probe -> if (network.reported(now) == Probes.Leave) probeNow()
                NetworkStep.Wait -> Unit
            }
        }
        is PathEvent.SocketGone -> return PathOutcome.Ends(ConnEnd.SocketFailed(event.fault))
        is PathEvent.Unattended, is PathEvent.TimerRan,
        is PathEvent.Wanted, is PathEvent.WantedAnew, is PathEvent.RouteHome, is PathEvent.NotAnswering,
        is PathEvent.Ahead, is PathEvent.StandbyLetGo, is PathEvent.Opened, is PathEvent.NotOpened, is PathEvent.Promoted,
        is PathEvent.BesideLost, is PathEvent.LeftClosed, is PathEvent.RoomAgain,
        -> Unit
    }
    return PathOutcome.GoesOn
}

/** Inside: the connection sends its probes on the socket it has at once, whatever the network was reported to be. */
private fun ConnParts.probeNow() {
    slots.ack.mustWrite()
    timer.nudge()
}

/** Inside: what a client's machine has its connection do, at [now]. */
internal fun ConnParts.does(
    now: Nanos,
    command: PathCommand.OfConnection,
) = when (command) {
    is PathCommand.Write -> slots.ack.mustWrite()
    is PathCommand.Probe -> timer.nudge()
    is PathCommand.Mark -> flight.path(now, command.mark)
    is PathCommand.MarkPush ->
        when (val paths = slots.paths) {
            is Paths.Client ->
                when (paths.paths.pushed()) {
                    Push.None -> Unit
                    Push.Pushed -> flight.path(now, PathMark.PushedOut)
                    Push.AtCapacity -> flight.path(now, PathMark.PushAtCapacity)
                    Push.Refused -> flight.path(now, PathMark.PushRefused)
                }
            is Paths.Server -> Unit
        }
    is PathCommand.MarkReport -> flight.network(now, command.change)
    is PathCommand.TellFailed -> sink.pathFailed(command.why)
    is PathCommand.TellMoved -> sink.pathChanged(PathChange.NetworkSwitched)
    is PathCommand.TellSilent ->
        when (val paths = slots.paths) {
            is Paths.Client -> sink.peerSilent(command.local, paths.paths.remote(), command.silentFor)
            is Paths.Server -> Unit
        }
    is PathCommand.TellAnswering -> sink.peerAnswers()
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

/** Offers the wake times of a client's machine; a server's paths have none. */
internal fun ConnParts.offerPathWake(sink: WakeSink) =
    when (val paths = slots.paths) {
        is Paths.Client -> paths.paths.machine.offerWake(sink, stage, streams.reads.waiting)
        is Paths.Server -> Unit
    }

/** Whether a client's socket is moving, or a server's peer is on more than one address. */
internal enum class PathCalm { Settled, Moving }

internal fun Paths.calm(): PathCalm =
    when (this) {
        is Paths.Client ->
            when (paths.machine.address()) {
                PeerAddress.Validated -> PathCalm.Settled
                PeerAddress.Unvalidated -> PathCalm.Moving
            }
        is Paths.Server ->
            when (paths.sorting()) {
                is Sorting.Fixed -> PathCalm.Settled
                is Sorting.ByAddress -> PathCalm.Moving
            }
    }
