@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: what a client's moves spend is here.

package com.ditchoom.socket.quic.core.path

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.socket.quic.QuicheRecvInfo
import com.ditchoom.socket.quic.SystemEntropy
import com.ditchoom.socket.quic.core.life.QuicheConnRef
import com.ditchoom.socket.quic.core.observe.Confined
import com.ditchoom.socket.quic.core.time.Span
import com.ditchoom.socket.quic.core.udp.SocketTicket

/**
 * What a client's moves spend, and the asks that spend it: the spare ids handed to the peer and read back retired, the
 * sockets asked of the loop, each named by a ticket minted here so every answer of the loop names its ask, and the
 * endpoint a move leaves, kept until the next one is left and then freed. Inside the connection only.
 */
@Confined
internal class MoveCosts(
    private val q: QuicheConnRef,
    ids: IdIssuer,
    random: SystemEntropy,
    factory: BufferFactory,
    private val free: (QuicheRecvInfo, Made) -> Unit,
    private val ask: (SocketAsk) -> Unit,
) {
    private var previous: Previous = Previous.None
    private val own = OwnIds(q, ids, random, factory)

    /** The ticket of the last socket asked of the loop; the connect's socket is [SocketTicket.FIRST]. */
    private var lastTicket = SocketTicket.FIRST

    /** The connection is established: the peer is given the spare ids a move needs. */
    fun established(): Issued = own.established()

    /** Hands the peer the ids the paths of moves to come use, pushing one out when [turn] allows ([OwnIds.topUp]). */
    fun topUp(turn: PushTurn) = own.topUp(turn)

    /** Replaces the ids the peer retired, once datagrams arrived ([OwnIds.replaceRetired]). */
    fun replaceRetired(arrived: Long) = own.replaceRetired(arrived)

    /** The connection settled on a new path ([OwnIds.landed]). */
    fun landed() = own.landed()

    /** What the last push-out came to, once ([OwnIds.took]). */
    fun pushed(): Push = own.took()

    /** The ticket the next socket asked of the loop is named by. */
    fun nextTicket(): SocketTicket = lastTicket.next().also { lastTicket = it }

    /** Asks the loop for a second socket, [ticket], where [wanted] says. */
    fun open(
        ticket: SocketTicket,
        wanted: MoveWanted,
    ) = ask(SocketAsk.OpenBeside(ticket, wanted))

    /** Asks the loop to carry on the second socket [ticket] from now on, reading the old one for [drain]. */
    fun promote(
        ticket: SocketTicket,
        drain: Span,
    ) = ask(SocketAsk.Promote(ticket, drain))

    /** Asks the loop to close the second socket [ticket], open or still being made. */
    fun close(ticket: SocketTicket) = ask(SocketAsk.CloseSecond(ticket))

    /** The second endpoint [local] is left: its path's id retired, its socket closed (once the loop's own close: a no-op), spent. */
    fun dropSecond(
        local: LocalAddr,
        id: LinkedId,
    ) {
        q.retire(id)
        close(local.socket)
        spend(local)
    }

    /** Ends [unfinished] ([dropSecond]): answers the endpoint the connection's path still leaves from. */
    fun abandon(unfinished: Move.Unfinished): Linked =
        when (unfinished) {
            is Move.Asked -> unfinished.from.also { close(unfinished.ticket) }
            is Move.Probing ->
                unfinished.from.also {
                    own.abandoned()
                    dropSecond(unfinished.to.local, LinkedId.Seq(unfinished.to.dcidSeq))
                }
            is Move.Stranded ->
                unfinished.from.also {
                    when (unfinished.why) {
                        Unprobed.ValidationFailed -> own.abandoned()
                        Unprobed.NoSpareId, Unprobed.MigrationRefused -> Unit
                    }
                    dropSecond(unfinished.at, unfinished.id)
                }
        }

    /** The endpoint kept when [on] is its socket, as the one a landing left while the loop drains it; else [otherwise]. */
    fun leftOr(
        on: SocketTicket,
        otherwise: LocalAddr,
    ): LocalAddr =
        when (val kept = previous) {
            is Previous.Held -> if (kept.local.socket == on) kept.local else otherwise
            is Previous.None -> otherwise
        }

    /** [local] is left behind: it is kept as the previous endpoint, and the one kept before it is freed. */
    fun spend(local: LocalAddr) {
        previous.held { left -> free(left.recvInfo, left.made) }
        previous = Previous.Held(local)
    }

    /** Hands [each] the endpoint kept, for its release, and frees the ids' own memory. */
    fun release(each: (LocalAddr) -> Unit) {
        previous.held(each)
        own.free()
    }
}
