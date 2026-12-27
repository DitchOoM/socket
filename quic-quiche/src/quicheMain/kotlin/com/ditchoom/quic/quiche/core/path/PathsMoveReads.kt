package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.core.life.PeerAddress
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.udp.SocketTicket

// How each arm of a client's [Move] reads: one `when` per question the connection asks of its paths.

/**
 * This move on another usable network: what failed on the network before says nothing of this one, so a stranded
 * endpoint is probed again at [now], one being validated is asked at the first pace again, and the move backs off afresh.
 */
internal fun Move.onNewNetwork(now: Nanos): Move =
    when (this) {
        is Move.Stranded -> retry.pace.reported(now).let { Move.Stranded(from, at, why, Retry(later(now, it.next), 0, it, now), toward) }
        is Move.Probing -> Move.Probing(from, to, 0, cadence.at(cadence.pace.reported(now)), toward)
        is Move.Landing -> paced { it.reported(now) }
        is Move.Settled, is Move.Asked -> this
    }

/** This move with the questions about the path it tests at the pace [next] makes of theirs; a stranded one is probed no later than that asks. */
internal inline fun Move.paced(next: (Pace) -> Pace): Move =
    when (this) {
        is Move.Probing ->
            when (val pace = next(cadence.pace)) {
                cadence.pace -> this
                else -> Move.Probing(from, to, failed, cadence.at(pace), toward)
            }
        is Move.Landing ->
            when (val on = promotion) {
                is Promotion.Validating ->
                    when (val pace = next(on.cadence.pace)) {
                        on.cadence.pace -> this
                        else -> Move.Landing(from, to, toward, Promotion.Validating(on.failed, on.cadence.at(pace)))
                    }
                is Promotion.Asked -> this
            }
        is Move.Stranded ->
            when (val pace = next(retry.pace)) {
                retry.pace -> this
                else -> again(retry.at(pace))
            }
        is Move.Settled, is Move.Asked -> this
    }

/** Hands [each] every endpoint this move holds. */
internal fun Move.locals(each: (LocalAddr) -> Unit) {
    when (this) {
        is Move.Settled -> each(on)
        is Move.Asked -> each(from)
        is Move.Probing -> {
            each(from)
            each(to)
        }
        is Move.Stranded -> {
            each(from)
            each(at)
        }
        is Move.Landing -> {
            each(from)
            each(to)
        }
    }
}

/** The endpoint quiche's active path leaves from while this move stands. */
internal fun Move.carrying(): LocalAddr =
    when (this) {
        is Move.Settled -> on
        is Move.Asked -> from
        is Move.Probing -> from
        is Move.Stranded -> from
        is Move.Landing -> to
    }

/** The endpoint of the other socket this move holds open, or the carrying one when it holds none. */
internal fun Move.second(): LocalAddr =
    when (this) {
        is Move.Settled -> on
        is Move.Asked -> from
        is Move.Probing -> to
        is Move.Stranded -> at
        is Move.Landing -> from
    }

/** Which endpoint of a move a datagram is read on. */
internal enum class ReadOn { Carrying, Second }

/**
 * Which endpoint a datagram that arrived on socket [on] is read on. While a move waits for a spare id, quiche has no
 * path for the second endpoint, so what arrives there is read on the carrying path, which can carry the id the peer
 * sends.
 */
internal fun Move.readOn(on: SocketTicket): ReadOn =
    when (this) {
        is Move.Settled, is Move.Asked -> ReadOn.Carrying
        is Move.Probing -> if (to.socket == on) ReadOn.Second else ReadOn.Carrying
        is Move.Stranded -> if (why != Unprobed.NoSpareId && at.socket == on) ReadOn.Second else ReadOn.Carrying
        is Move.Landing -> if (from.socket == on) ReadOn.Second else ReadOn.Carrying
    }

/**
 * How a close and the ACK hold read the path: unvalidated while a second socket's path is probed or stranded. A
 * socket asked of the loop, a move waiting for a spare id and a landing add no unvalidated path to quiche.
 */
internal fun Move.address(): PeerAddress =
    when (this) {
        is Move.Probing, is Move.Stranded -> PeerAddress.Unvalidated
        is Move.Landing ->
            when (promotion) {
                is Promotion.Validating -> PeerAddress.Unvalidated
                is Promotion.Asked -> PeerAddress.Validated
            }
        is Move.Settled, is Move.Asked -> PeerAddress.Validated
    }

/** Whether the connection is settled on a socket that already serves [wanted]: on its address, whatever the port. */
internal fun Move.settledOn(wanted: MoveWanted): Served =
    when (this) {
        is Move.Settled -> on.key.carries(wanted)
        is Move.Unfinished, is Move.Landing -> Served.Not
    }

/** Whether a move is open for the rebind ladder: from its ask until quiche migrated, while one [held] waits, or landing. */
internal fun Move.moving(held: HeldMove): Moving =
    when (this) {
        is Move.Asked, is Move.Probing, is Move.Stranded -> Moving.Open
        is Move.Landing -> Moving.Landing
        is Move.Settled ->
            when (held) {
                is HeldMove.None -> Moving.Settled
                is HeldMove.Unconfirmed, is HeldMove.Waiting, is HeldMove.Kept -> Moving.Open
            }
    }

/** How many bytes quiche may write into one datagram while this move stands. */
internal fun Move.window(full: Window): Window =
    when (this) {
        is Move.Settled, is Move.Asked -> full
        is Move.Landing ->
            when (promotion) {
                is Promotion.Validating -> full.whileValidating()
                is Promotion.Asked -> full
            }
        is Move.Probing, is Move.Stranded -> full.whileValidating()
    }

internal fun Move.sorting(): Sorting =
    when (this) {
        is Move.Settled -> on.fixed
        is Move.Asked -> from.fixed
        is Move.Probing, is Move.Stranded, is Move.Landing -> Sorting.ByAddress
    }

/** Where a datagram quiche wrote from the local address at [from] goes: out of the socket that holds that address. */
internal fun Move.outgoing(
    q: QuicheConnRef,
    from: Long,
): Outgoing {
    val carrying = carrying()
    if (q.addressIs(from, carrying.key)) return carrying.out
    val second = second()
    return if (second !== carrying && q.addressIs(from, second.key)) second.out else Outgoing.Dropped
}

/** Offers the time the next challenge, abandonment or probe of this move, or an ask's end, falls due; nothing when settled or landing. */
internal fun Move.offerWake(sink: WakeSink) =
    when (this) {
        is Move.Stranded -> sink.offer(retry.due)
        is Move.Probing -> {
            sink.offer(cadence.challengeDue)
            sink.offer(cadence.abandonAt)
        }
        is Move.Asked -> sink.offer(abandonAt)
        is Move.Landing ->
            when (val now = promotion) {
                is Promotion.Validating -> {
                    sink.offer(now.cadence.challengeDue)
                    sink.offer(now.cadence.abandonAt)
                }
                is Promotion.Asked -> Unit
            }
        is Move.Settled -> Unit
    }

/**
 * Whether a move open now already goes where [wanted] says, toward its address on its network: the move [held], else
 * the one unfinished or landing. With no move open, a want for the address the connection carries on is served, on
 * whatever network it names: a network change there is the edge's to rehome.
 */
internal fun Move.serves(
    held: HeldMove,
    wanted: MoveWanted,
): Served {
    val open =
        when (held) {
            is HeldMove.Unconfirmed -> held.wanted
            is HeldMove.Waiting -> held.wanted
            is HeldMove.Kept -> held.wanted
            is HeldMove.None ->
                when (this) {
                    is Move.Settled ->
                        return on.key
                            .carries(wanted)
                    is Move.Asked -> toward
                    is Move.Probing -> toward
                    is Move.Stranded -> toward
                    is Move.Landing -> toward
                }
        }
    return open.serves(wanted)
}

/**
 * Whether a move open now already goes where [wanted], a socket on a port of its own at the address the connection carries
 * on, says: unlike [serves], the carrying socket serves nothing, since [wanted] asks for another one.
 */
internal fun Move.reopens(
    held: HeldMove,
    wanted: MoveWanted,
): Served =
    when (this) {
        is Move.Settled ->
            when (held) {
                is HeldMove.None -> Served.Not
                is HeldMove.Unconfirmed, is HeldMove.Waiting, is HeldMove.Kept -> serves(held, wanted)
            }
        is Move.Asked, is Move.Probing, is Move.Stranded, is Move.Landing -> serves(held, wanted)
    }

/** Where an unfinished move is headed. */
internal fun Move.Unfinished.heading(): MoveWanted =
    when (this) {
        is Move.Asked -> toward
        is Move.Probing -> toward
        is Move.Stranded -> toward
    }
