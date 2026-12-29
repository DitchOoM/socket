package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.quiche.core.udp.LeftSocket
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/**
 * What a client's machine has done, in the machine's own words: each is one or a few [PathCommand]s that [hands] carries out at once. The
 * sockets it asks for are named by tickets minted here, so every answer of the loop names its ask.
 */
@Confined
internal class PathActs(
    private val hands: PathHands,
) {
    /** The ticket of the last socket asked of the loop; the connect's socket is [SocketTicket.FIRST]. */
    private var lastTicket = SocketTicket.FIRST

    fun take(opened: PathEvent.Opened): PathEnd = hands.take(opened.ticket, opened.local, opened.prior)

    fun ask(
        end: PathEnd,
        toward: MoveWanted,
    ): PathAnswer = hands.run(PathCommand.Ask(end, toward.need))

    fun carry(end: PathEnd): PathAnswer = hands.run(PathCommand.Carry(end))

    fun resend(left: PathEnd) = said(PathCommand.Resend(left))

    fun retire(left: PathEnd) = said(PathCommand.Retire(left))

    fun leave(left: PathEnd) = said(PathCommand.Leave(left))

    fun supplyIds(ids: PathCommand.SupplyIds) = said(ids)

    /** The ticket the next socket asked of the loop is named by. */
    fun nextTicket(): SocketTicket = lastTicket.next().also { lastTicket = it }

    fun open(
        ticket: SocketTicket,
        wanted: MoveWanted,
    ) = said(SocketAsk.OpenBeside(ticket, wanted))

    fun promote(
        ticket: SocketTicket,
        left: LeftSocket = LeftSocket.ReadOnly,
    ) = said(SocketAsk.Promote(ticket, left))

    fun holdSeveral(): PathAnswer = hands.run(PathCommand.HoldSeveral)

    /** [end]'s path was opened ahead and is kept, with its socket. */
    fun keepBeside(end: PathEnd) {
        said(PathCommand.Keep(end))
        said(SocketAsk.KeepBeside(end.socket))
    }

    /** [end]'s path, which no move holds, is given up with its socket. */
    fun letGo(end: PathEnd) = drop(end)

    fun close(ticket: SocketTicket) = said(SocketAsk.CloseBeside(ticket))

    /** Ends [unfinished], its path's id retired and its socket closed: answers the end the connection still leaves from. */
    fun abandon(unfinished: Move.Unfinished): PathEnd =
        when (unfinished) {
            is Move.Asked -> close(unfinished.ticket)
            is Move.Probing -> {
                said(PathCommand.IdUnseen)
                drop(unfinished.to)
            }
            is Move.Stranded -> {
                when (unfinished.why) {
                    Unprobed.ValidationFailed -> said(PathCommand.IdUnseen)
                    Unprobed.NoSpareId, Unprobed.MigrationRefused -> Unit
                }
                drop(unfinished.at)
            }
        }.let { unfinished.carrying() }

    private fun drop(end: PathEnd) {
        retire(end)
        close(end.socket)
        leave(end)
    }

    /** One that is never refused. */
    fun said(command: PathCommand.OfHands) {
        hands.run(command)
    }
}
