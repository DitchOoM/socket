@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: every Paths variant lives in one.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.sansio.SystemEntropy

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
    val machine = ClientMachine(ends.first.end, facts, this, PathSilence(facts, silence), network, silence.spread)

    override fun run(command: PathCommand.OfHands): PathAnswer {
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
            is PathCommand.Ping -> q.api.connSendAckEliciting(q.handle)
        }
        return PathAnswer.Done
    }

    override fun take(
        ticket: SocketTicket,
        local: PeerKey,
        prior: RttPrior,
    ): PathEnd = peer.endAt(local, prior, ticket).also(ends::take).end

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
        return if (second !== carrying && q.addressIs(from, second.key)) ends.of(second).out else Outgoing.Dropped
    }

    /** Where the carrying socket sends, whichever address quiche wrote a datagram for. */
    fun fromSocket(): Outgoing.To = ends.of(machine.carrying).out

    /** Hands [each] every end this connection made, for its release, and frees the paths' own memory. */
    fun made(each: (LocalAddr) -> Unit) {
        ends.each(each)
        own.free()
        events.free()
    }
}
