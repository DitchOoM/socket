@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import kotlin.jvm.JvmInline

/**
 * A protocol over datagrams: the datagram sibling of [com.ditchoom.sansio.Machine]. Where a `Machine` has one ordered byte
 * stream, this has any number of peers and any number of local ends, and every unit it is given is a whole datagram with
 * an address on each side. Confined: its host calls it from one place at a time. No I/O, no clock, no suspension; a machine
 * must not block or call user code.
 *
 * The rules every datagram machine meets (the same six as `Machine`'s, with the stream words taken out):
 * 1. Inbound is whole and offered once. [onDatagram] is given one datagram and it is gone after the call: nothing is offered
 *    again, so there is no "read what you can use and keep the rest" and no partial frame. A machine that wants the bytes
 *    later copies them. A datagram it cannot use it ignores: dropping one is not an error.
 * 2. Peers are keys, not connections. A machine tells peers apart by [PeerKey] (equal bits are one peer) and the
 *    local end a datagram came to by `on`, which is the [PeerKey] its host registered the link under.
 * 3. Output has one path: [onFlush] writes what is owed, through the [DatagramOutlet]; every other call only records what it
 *    brought.
 * 4. Waits are only [DatagramWake.Idle] (call me when a datagram, a refusal or room arrives) or [DatagramWake.at] a time. A
 *    machine has no other way to ask for a call: there is no hold, no re-offer and no abort, because a datagram has
 *    nothing to hold, offer again or abort.
 * 5. Time is an argument: deadlines are the [DatagramWake] a flush answers and the `now` of the next call.
 * 6. Nothing allocates per datagram, per flush or per turn in steady state. The `payload` is the host's memory, lent for the
 *    call: a machine reads it forward from its position and must neither keep it, nor move its limit past where it was
 *    lent, nor write to it.
 *
 * What a machine throws ends it whole, for all its peers: its links are closed and it is called no more. A shared loop goes on with its
 * other machines ([com.ditchoom.io.datagram.DatagramHost] itself only passes the throw on to whoever turns it).
 *
 * Any method added here later has a body, so a machine written before it still runs. **A machine that carries another one is a [PassingLayer]**,
 * which passes such news on; one written with `by` or by hand would swallow it.
 */
@InternalIoApi
@MustUseReturnValues
interface DatagramMachine {
    /**
     * The path over the local end [on] can carry this machine's data from now on: its link is hosted, or the layer below has done what comes
     * first (a handshake, a search for a way). [peer] is who is at the other side, [PeerKey.Unknown] where datagrams come from anybody. [info]
     * is what the link says of itself ([LinkFacts]) and what each layer below added to it, the proven identity of the peer for one. Told once
     * for each end, before its first datagram and in the turn after it was added; an end that is gone before that is only told as lost.
     */
    fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    )

    /** The datagram [d] arrived. Its payload's `remaining()` is its length. Lent for this call only; see rule 6. */
    fun onDatagram(
        d: Arrived,
        now: Nanos,
    )

    /**
     * A datagram from [from] to the local end [on] was larger than a receive slot ([DatagramSlots]) and was dropped: none of it is left. A
     * protocol that can ask again another way (DNS over TCP) does so; for most it is a loss like any other. [on] is the end the link is hosted
     * under. A layer whose own datagrams these are (a handshake's) keeps it; else it is its upper machine's news.
     */
    fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    )

    /**
     * The network refused a datagram this machine sent from [on] to [peer], for [why]: a port unreachable, no route, too large.
     * That datagram is consumed, and the machine's others went on. Called after the flush that offered it, before the next.
     */
    fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    )

    /**
     * The local end [on] can send and receive no more, for [why]: its link was refused as a whole (not for one peer) or its
     * host closed it. Called once per end; the machine goes on over the ends that are left.
     */
    fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    )

    /**
     * Write what you owe, through [out]. Called after every turn that gave the machine news, when room appears, and at the time
     * you last answered. The only place output is written. A datagram [out] refuses ([Put.Full]) is kept and offered again
     * by the next flush.
     */
    fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake
}

/**
 * Where [DatagramMachine.onFlush] writes. A datagram is written into the host's own memory, one slot of it, and ended with
 * [cut] (written in place) or [put] (copied in): either way the host sends it from the one block with no further copy.
 */
@InternalIoApi
@MustUseReturnValues
interface DatagramOutlet {
    /**
     * Room for the next datagram sent from the local end [on] ([PeerKey.Unknown] when there is one), lent until the next
     * call on this outlet: its position is the datagram's first byte and its `remaining()` is the room now (at most the host's slot
     * size); zero means full, or that [on] is not one of the host's local ends. Write the payload, then [cut] it.
     */
    fun buffer(on: PeerKey): WriteBuffer

    /**
     * Ends the datagram written into the last [buffer] and sends it to [to], from the end that call named. [Put.Full]
     * changes nothing: the bytes are dropped and [buffer] is still the next slot. A datagram of no bytes is refused as
     * [Put.Full] too, and so is a cut with no [buffer] before it. [with] is what it asks of the network besides its bytes; what the link does
     * not obey ([LinkFacts.Honours]) it ignores.
     */
    fun cut(
        to: PeerKey,
        with: SendOptions = SendOptions.Plain,
    ): Put

    /**
     * Copies the bytes from [payload]'s position to its limit as one datagram, for a core that holds its own buffer. [payload] is as it was
     * afterwards, position and limit, so the same one can be put again: to another peer, or at the next try. [on] is this side's end and [to]
     * the peer; where no link carries [on] nothing is sent, and the machine hears it in the same turn
     * ([DatagramMachine.onPeerRefused], [DatagramRefusal.PeerRefusal.NoSuchEnd], with both as they were named here). [Put.Full] changes nothing. A payload larger than a slot
     * is [Put.Full] too: it cannot be sent, whatever the room.
     */
    fun put(
        to: PeerKey,
        on: PeerKey,
        payload: ReadBuffer,
        with: SendOptions = SendOptions.Plain,
    ): Put {
        val room = buffer(on)
        if (payload.remaining() == 0 || room.remaining() < payload.remaining()) return Put.Full
        val start = payload.position()
        room.write(payload)
        payload.position(start)
        return cut(to, with)
    }

    /**
     * Whether a link carries the local end [end], so "no room now" can be told from "no such end": [buffer] shows no room for both. The host
     * answers from its links; a layer that wraps an outlet passes the question on under its own names.
     */
    fun carries(end: PeerKey): EndCarried = EndCarried.Yes

    /**
     * The most payload a datagram to [to] from [on] carries now: the link's [DatagramLink.maxPayload], held to the slot size.
     * **The answer can drop between two flushes**, and a datagram already cut to the larger size is then refused (told through
     * [DatagramMachine.onPeerRefused] as a too-large refusal) and not sent: a machine reads this at every flush it sizes a datagram
     * by, and re-segments what a refusal named, never repeating the size that was refused.
     */
    fun maxPayload(
        to: PeerKey,
        on: PeerKey,
    ): PayloadLimit

    /**
     * The route epoch of the link behind [on]: when it changes, what [maxPayload] learned starts again.
     */
    fun pathEpoch(on: PeerKey): PathEpoch
}

/** Whether a local end can be sent from. Closed. */
@InternalIoApi
enum class EndCarried { Yes, NoSuchEnd }

/** When a [DatagramMachine] wants its next call after a flush: only on news, or at a time. */
@InternalIoApi
@JvmInline
value class DatagramWake private constructor(
    private val raw: Long,
) {
    /** Branches on the answer. */
    inline fun <R> fold(
        idle: () -> R,
        at: (time: Nanos) -> R,
    ): R = if (isIdle) idle() else at(time())

    /** Whether the machine asked for no time. */
    val isIdle: Boolean get() = raw == IDLE_RAW

    /** The time asked for. @throws IllegalStateException when [isIdle]. */
    @PublishedApi
    internal fun time(): Nanos {
        check(!isIdle) { "an idle wake has no time" }
        return Nanos(raw)
    }

    /** The earlier of two wakes; an idle one gives way to a timed one. */
    fun earlier(other: DatagramWake): DatagramWake =
        when {
            isIdle -> other
            other.isIdle -> this
            else -> if (raw <= other.raw) this else other
        }

    override fun toString(): String = if (isIdle) "DatagramWake.Idle" else "DatagramWake.at($raw)"

    @InternalIoApi
    companion object {
        private const val IDLE_RAW = -1L

        /** Call me when a datagram, a refusal or room arrives. */
        val Idle: DatagramWake = DatagramWake(IDLE_RAW)

        /** As [Idle], and also no later than [time]. A time already past means now. */
        fun at(time: Nanos): DatagramWake = DatagramWake(time.raw.coerceAtLeast(0L))
    }
}
