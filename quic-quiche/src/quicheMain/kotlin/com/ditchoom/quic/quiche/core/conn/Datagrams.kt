package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.PeerTransportParams
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.stream.Backlog

/**
 * The room a received DATAGRAM frame is read into: an Ethernet frame's 1500 bytes, more than the 1452-byte default UDP
 * payload, and so any frame within it, carries.
 */
internal const val DATAGRAM_ROOM = 1500

/** Whether a connection's received datagrams reach its receivers: at once, or, a server's, once its handshake completed. */
internal enum class DatagramGate { Open, UntilHandshake }

/** Where a batch receive stands after [DatagramBox.lend]: lent datagrams, or parked until one arrives. */
internal enum class Receipt { Delivered, Parked }

/** A batch receive parked in the box: told once datagrams are held for it to take. Runs inside the connection. */
internal interface BatchWaiter {
    /** The receiver's hold on what it is lent; one per receiver, whichever receive is under way. */
    val lease: BatchLease

    /** What the box holds while this batch is parked: made once with the receive, so parking allocates nothing. */
    val parking: BatchReader.Parked

    /** The datagram [length] bytes long in [buffer], lent to the batch from its first byte. */
    fun lent(
        buffer: PlatformBuffer,
        length: Int,
    )

    /** Datagrams arrived for the parked batch: it takes them by lending again. */
    fun arrived()

    /** The connection ended with the batch still parked. */
    fun connectionEnded(end: ConnEnd)
}

/** Inside, at [now]: the datagram work of an established connection, served each turn: the room is read, what quiche received moves on, and idle send memory is let go. */
internal fun Datagrams.wake(now: Nanos) =
    when (this) {
        is Datagrams.Off -> Unit
        is Datagrams.On -> {
            out.readRoom()
            box.drain(now)
            out.trim(now)
        }
    }

/** Inside: what quiche's receive queue dropped is counted, as of [read], a statistics read made just now. */
internal fun Datagrams.counted(read: QuicStatsRead) =
    when (this) {
        is Datagrams.Off -> Unit
        is Datagrams.On -> box.counted(read)
    }

/**
 * Whether datagrams are negotiated, read once the peer's transport parameters are known (at the handshake's completion, or at a
 * server's accepted 0-RTT, whose ClientHello carried them): this end enabled them, and the peer sent a `max_datagram_frame_size`
 * above 0. RFC 9221 section 3: the parameter's absence, and its default of 0, mean the endpoint does not support DATAGRAM frames.
 * A peer whose parameters are not yet known cannot be asked here: a handshake does not complete, and 0-RTT is not accepted, before
 * they are, so that answer is [Negotiation.None] only to be total.
 */
internal fun Datagrams.negotiation(peer: PeerTransportParams): Negotiation =
    when (this) {
        is Datagrams.Off -> Negotiation.None
        is Datagrams.On ->
            when (peer) {
                is PeerTransportParams.NotYetNegotiated -> Negotiation.None
                is PeerTransportParams.Negotiated -> if (peer.maxDatagramFrameSize > 0L) Negotiation.Negotiated else Negotiation.None
            }
    }

/** Inside: the room a datagram has is read now, so a connection handed out before its handshake completed (a server's accepted 0-RTT) has it. */
internal fun Datagrams.readRoom() =
    when (this) {
        is Datagrams.Off -> Unit
        is Datagrams.On -> out.readRoom()
    }

/** Inside, at [now]: the handshake's completion was reported, so held datagrams reach their receivers. */
internal fun Datagrams.opened(now: Nanos) =
    when (this) {
        is Datagrams.Off -> Unit
        is Datagrams.On -> box.opened(now)
    }

/** Inside: quiche has read a datagram, at [now]. */
internal fun Datagrams.received(now: Nanos) =
    when (this) {
        is Datagrams.Off -> Unit
        is Datagrams.On -> box.drain(now)
    }

/** Inside, as a write begins or its output runs dry at [now]: queued sends go to quiche, which may then have more to write. */
internal fun Datagrams.refill(now: Nanos): Refill =
    when (this) {
        is Datagrams.Off -> Refill.Nothing
        is Datagrams.On -> out.feed(now)
    }

/** Inside, as a write's output ran dry at [now]: queued sends go to quiche only when its queue emptied. */
internal fun Datagrams.refillDry(now: Nanos): Refill =
    when (this) {
        is Datagrams.Off -> Refill.Nothing
        is Datagrams.On -> out.refillDry(now)
    }

/** Inside: quiche wrote a packet, which may have taken datagrams out of its queue. */
internal fun Datagrams.quicheWrote() =
    when (this) {
        is Datagrams.Off -> Unit
        is Datagrams.On -> out.quicheWrote()
    }

/** Inside: a write is over. */
internal fun Datagrams.wroteOut() =
    when (this) {
        is Datagrams.Off -> Unit
        is Datagrams.On -> out.wroteOut()
    }

/** Whether datagrams wait to be sent. */
internal fun Datagrams.backlog(): Backlog =
    when (this) {
        is Datagrams.Off -> Backlog.None
        is Datagrams.On -> out.backlog()
    }

/** Inside: the connection's close point, with [end]: nothing more is sent; none are left to write. */
internal fun Datagrams.closed(end: ConnEnd): Datagrams {
    when (this) {
        is Datagrams.Off -> Unit
        is Datagrams.On -> out.close(end)
    }
    return Datagrams.Off
}

/** Whether the end holds the datagrams no receive took for the receives after it, or drops them, counted. */
internal enum class DatagramHold { ReadOut, Drop }

/**
 * Inside, at the end at [now], with quiche alive and before the end is published: the datagrams quiche holds that no
 * receive took, read out for the receives after the end, or dropped and counted as [hold] says.
 */
internal fun Datagrams.heldAtEnd(
    now: Nanos,
    hold: DatagramHold,
): HeldDatagrams =
    when (this) {
        is Datagrams.Off -> HeldDatagrams.None
        is Datagrams.On -> box.heldAtEnd(now, hold)
    }

/** Inside: the connection ended with [end]. */
internal fun Datagrams.endAll(end: ConnEnd) =
    when (this) {
        is Datagrams.Off -> Unit
        is Datagrams.On -> {
            out.close(end)
            box.endAll(end)
        }
    }

/** Any thread: the bytes one datagram may carry as of the connection's last turn, or 0. */
internal fun Datagrams.maxBytes(): Int =
    when (this) {
        is Datagrams.Off -> 0
        is Datagrams.On -> out.room().maxBytes()
    }
