package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.path.PathNews
import com.ditchoom.quic.quiche.core.udp.CarryingRoom
import com.ditchoom.quic.quiche.core.udp.SendBatch

/**
 * Inside: what the room a serve [found] on the carrying socket is to its write. A server's socket carries every peer, a handshake has one path, and a
 * close goes behind what waits: each is written as if there was room.
 */
internal fun ConnParts.roomToWrite(found: CarryingRoom): CarryingRoom =
    found.fold(
        open = { found },
        waits = {
            when {
                role == QuicRole.Server || life.view() !is Life.Open || life.linger.sending() -> CarryingRoom.Open
                handshake.confirmation() == Confirmation.Pending -> CarryingRoom.Open
                else -> found
            }
        },
    )

/**
 * Inside: whether what waits for room was overtaken: the path that carries is silent, and quiche's timer ran since it was last asked, so quiche
 * itself sends anew what it has no answer to. RFC 9002 section 5.1 takes a packet's round trip from the time it was written: one that waited out a
 * silence here and left then would be measured as the silence's length, and the path's next probe timeouts would be as long (section 6.2.1).
 * Dropped it is a lost datagram, which quiche replaces with newer acknowledgements (RFC 9000 section 13.3).
 */
internal fun ConnParts.overtaken(): Boolean = egress.timerOutput() == TimerOutput.Owed && silent()

/** Inside: whether the path that carries a client is silent ([PathNews.Silent]). */
internal fun ConnParts.silent(): Boolean =
    when (val paths = slots.paths) {
        is Paths.Client ->
            paths.paths.machine.silence
                .now() is PathNews.Silent
        is Paths.Server -> false
    }

/** The serve's write: everything into [out], or, while datagrams wait for [room] on the carrying socket, what leaves from others into [beside]. */
internal fun ConnParts.writeInto(
    out: SendBatch,
    beside: SendBatch,
    room: CarryingRoom,
): Wrote =
    room.fold(
        open = { writeOut(out, slots.paths) },
        waits = { full ->
            when (val paths = slots.paths) {
                is Paths.Client -> egress.writeBeside(beside, paths, full, flight, slots.pacing)
                is Paths.Server -> writeOut(out, paths)
            }
        },
    )

/**
 * What a serve that ended as [wrote] left, having [found] the carrying socket so. What goes behind a client's waiting datagrams (a close) and finds the
 * batch full is written once there is room: serving again brings nothing before.
 */
internal fun ConnParts.leftBy(
    wrote: Wrote,
    found: CarryingRoom,
    room: CarryingRoom,
): Collected {
    val behind = role == QuicRole.Client && found != CarryingRoom.Open && room == CarryingRoom.Open
    return if (behind && wrote == Wrote.BatchFull) Collected.HeldBack else wrote.collected()
}

/** What a turn whose ACK waits leaves: a serve again in this pass, or nothing until the reply, the deadline or [found] room. */
internal fun AckStep.collected(found: CarryingRoom): Collected =
    when (this) {
        AckStep.UntilPassEnds -> Collected.MoreWaiting
        AckStep.Write, AckStep.UntilReply -> if (found == CarryingRoom.Open) Collected.Everything else Collected.HeldBack
    }
