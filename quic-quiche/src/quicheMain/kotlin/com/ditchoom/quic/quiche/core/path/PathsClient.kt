@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: every Paths variant lives in one.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.QUICHE_ERR_INVALID_STATE
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SockAddr
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.decodePeerKey
import com.ditchoom.sansio.SystemEntropy

/** Whether a client's paths are asked of quiche by their addresses, one at a time, or by their ids. */
internal sealed interface PathsHeld {
    data object One : PathsHeld

    class Several(
        val paths: PathsById,
    ) : PathsHeld
}

/**
 * A client's paths on quiche: [machine] decides, and this does what it says of quiche and of the sockets. It holds what quiche's calls need:
 * the local ends of the paths, the events' memory and the connection's own ids. Where a datagram quiche wrote leaves, and what quiche is told
 * of one that came, is looked up here by the socket the machine names.
 */
@Confined
internal class ClientPaths(
    private val q: QuicheConnRef,
    /** The path the connection was opened on: its send info and statistics. */
    val opened: SinglePath,
    factory: BufferFactory,
    ids: IdIssuer,
    random: SystemEntropy,
    free: (QuicheRecvInfo, Made) -> Unit,
    private val asks: (SocketAsk) -> Unit,
    silence: SilenceRule,
    network: NetworkWatch,
) : PathHands {
    private val events = PathEvents(q, factory)
    private val peer = TowardPeer(q, opened, factory)
    private val own = OwnIds(q, ids, random, factory)
    private val ends = PathEnds(peer.first(), free)
    private val facts = QuicheFacts(q, events)
    val machine = ClientMachine(ends.first.end, facts, this, PathSilence(facts, silence), network, silence.spread, silence.home)

    override fun run(command: PathCommand.OfHands): PathAnswer =
        when (val now = facts.held) {
            is PathsHeld.One -> runOnOne(command)
            is PathsHeld.Several -> runOnSeveral(command, now.paths)
        }

    /** The commands that several paths change; every other is the same. */
    private fun runOnSeveral(
        command: PathCommand.OfHands,
        paths: PathsById,
    ): PathAnswer {
        when (command) {
            is PathCommand.Ask -> return paths.ask(ends.of(command.end), command.need)
            is PathCommand.Carry -> return paths.carry(ends.of(command.end))
            is PathCommand.Keep -> paths.keep(command.end)
            is PathCommand.Retire -> paths.abandon(ends.of(command.end))
            is PathCommand.SupplyIds -> {
                own.topUp(if (paths.firstCarries()) command.turn else PushTurn.Held)
                paths.supply()
            }
            is PathCommand.ReplaceIds -> {
                own.replaceRetired(machine.arrivals)
                paths.follow(machine.arrivals)
            }
            // A path's id goes with the path.
            is PathCommand.IdUnseen, is PathCommand.HoldSeveral -> Unit
            is SocketAsk, is PathCommand.Resend, is PathCommand.Leave, is PathCommand.FirstIds, is PathCommand.Ping -> return runOnOne(
                command,
            )
        }
        return PathAnswer.Done
    }

    private fun holdSeveral(): PathAnswer =
        when (val made = peer.table()) {
            is TableMade.NotNative -> PathAnswer.Refused(QUICHE_ERR_INVALID_STATE)
            is TableMade.Made -> {
                facts.holds(PathsHeld.Several(PathsById(q, peer, own, made.table, ends.first.end)))
                PathAnswer.Done
            }
        }

    private fun runOnOne(command: PathCommand.OfHands): PathAnswer {
        when (command) {
            is PathCommand.Ask -> return peer.probe(ends.of(command.end))
            is PathCommand.Carry -> return peer.migrate(ends.of(command.end))
            is SocketAsk -> asks(command)
            is PathCommand.Resend -> peer.requeue(ends.of(command.end))
            is PathCommand.Retire -> peer.retire(ends.of(command.end))
            is PathCommand.Leave -> ends.leave(command.end)
            is PathCommand.SupplyIds -> own.topUp(command.turn)
            is PathCommand.FirstIds -> own.established()
            is PathCommand.ReplaceIds -> own.replaceRetired(machine.arrivals)
            is PathCommand.IdUnseen -> own.abandoned()
            is PathCommand.HoldSeveral -> return holdSeveral()
            // A connection of one path keeps none beside it.
            is PathCommand.Keep -> Unit
            is PathCommand.Ping -> q.api.connSendAckEliciting(q.handle)
        }
        return PathAnswer.Done
    }

    override fun take(
        ticket: SocketTicket,
        local: PeerKey,
        prior: RttPrior,
    ): PathEnd = peer.endAt(local, prior, ticket).also(ends::take).end

    /** The peer's address, the same on every path. */
    fun remote(): PeerKey = q.api.decodePeerKey(opened.peer.address)

    /** The connection's statistics, its socket that carries being on [network]. */
    fun stats(network: NetworkId): QuicStatsRead = opened.stats { machine.placeOf(it, network) }

    /** What the last push-out of the client's own ids came to, once ([OwnIds.took]). */
    fun pushed(): Push = own.took()

    /** What quiche is told of a datagram that came on socket [on] at [now]. */
    fun recvFrom(
        on: SocketTicket,
        now: Nanos,
    ): RecvFrom = ends.readAt(machine.arrived(now, on), machine.carrying).info

    fun sorting(): Sorting = if (machine.apart()) Sorting.ByAddress else ends.of(machine.carrying).fixed

    /** Where a datagram quiche wrote from the local address at [from] goes: out of the socket that holds that address. */
    fun outgoing(from: Long): Outgoing {
        val carrying = machine.carrying
        if (q.addressIs(from, carrying.key)) return ends.of(carrying).out
        val second = machine.second
        if (second !== carrying && q.addressIs(from, second.key)) return ends.of(second).out
        val spare = machine.spare
        return if (spare !== carrying && q.addressIs(from, spare.key)) ends.of(spare).out else Outgoing.Dropped
    }

    /** [each] of the local addresses this client's paths leave from, as quiche is told them, but the one on the socket [full]. */
    inline fun eachEndBeside(
        full: SocketTicket,
        each: (SockAddr) -> Unit,
    ) {
        val carrying = machine.carrying
        val second = machine.second
        val spare = machine.spare
        if (carrying.socket != full) each(sockAddrAt(carrying))
        if (second !== carrying && second.socket != full) each(sockAddrAt(second))
        if (spare !== carrying && spare !== second && spare.socket != full) each(sockAddrAt(spare))
    }

    fun sockAddrAt(end: PathEnd): SockAddr = peer.sockAddrOf(ends.of(end))

    /** Where the carrying socket sends, whichever address quiche wrote a datagram for. */
    fun fromSocket(): Outgoing.To = ends.of(machine.carrying).out

    /** Hands [each] every end this connection made, for its release, and frees the paths' own memory. */
    fun made(each: (LocalAddr) -> Unit) {
        ends.each(each)
        own.free()
        events.free()
        when (val now = facts.held) {
            is PathsHeld.One -> Unit
            is PathsHeld.Several -> now.paths.free()
        }
    }
}
