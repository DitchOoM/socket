@file:OptIn(ExperimentalAtomicApi::class, ExperimentalSansIoApi::class, InternalIoApi::class, InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Offered
import com.ditchoom.io.Unclaimed
import com.ditchoom.io.loop.Counter
import com.ditchoom.io.loop.Published
import com.ditchoom.io.within
import com.ditchoom.quic.AcceptQueueLength
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.WaitEnd
import com.ditchoom.quic.quiche.core.conn.LeftUnread
import com.ditchoom.quic.quiche.core.demux.AcceptRoom
import com.ditchoom.quic.quiche.core.demux.LineRoom
import com.ditchoom.quic.quiche.core.demux.WaitingBytes
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.time.Duration

/**
 * What a server offered and no accept took yet: at most [length], oldest first. Each has one owner: this, or the accept that returned with it, so
 * an accept that is cancelled leaves its connection here for the next one.
 *
 * One that [ends] while it waits stays when it holds something nobody read, and counts among the [length]. While all that wait hold [room] or
 * more, nobody new is let in; nobody who waits is cut for that. Only one that ends while the ended ones hold as much by themselves does not stay:
 * so they hold at most that and what the last of them had. One that holds nothing leaves, and the next one offered gets its place: the places
 * themselves are never more than [length] either, however many come and end with nobody accepting.
 */
@Published
internal class AcceptLine<E : Any>(
    private val length: AcceptQueueLength,
    /** What those that wait may hold together before the line takes nobody new. */
    private val room: ByteCount,
) : AcceptRoom {
    private val places = Unclaimed<Place<E>>()

    /** The places in the line whose connection left, and some that a taker came past since. */
    private val vacant = Unclaimed<Place<E>>()
    private val count = AtomicInt(0)
    private val made = Counter()
    private val live = Counter()
    private val ended = EndedBytes(room)

    val waiting: Int get() = count.load()

    /** The places of the line, the vacant ones included: what the line itself holds of memory. */
    val depth: Long get() = made.value()

    /** The bytes the ended ones in the line hold for whoever accepts them. */
    val heldByEnded: Long get() = ended.value()

    /** The bytes that arrived for the open ones in the line. */
    val arrivedForOpen: Long get() = live.value()

    override fun now(): LineRoom =
        if (count.load() < length.connections && live.value() + ended.value() < room.inWholeBytes) LineRoom.Free else LineRoom.Full

    /** For one connection, once. */
    fun ticket(): LineTicket<E> = LineTicket(WaitingBytes(live))

    /** Any thread: [element] waits here as [ticket] unless the answer says otherwise; it is the caller's then. */
    fun offer(
        ticket: LineTicket<E>,
        element: E,
    ): LineOffer {
        if (reserved() == LineRoom.Full) return LineOffer.Full
        val held = Held.One(element, PlaceHolds.Open(ticket.arrivals))
        val place =
            when (val given = place(held)) {
                is Given.At -> given.place
                is Given.Closed -> return LineOffer.Closed.also { released() }
            }
        return when (val stood = ticket.stands(place, held)) {
            is Stood.Here -> LineOffer.Kept
            is Stood.EndedBefore ->
                when (settled(place, held, stood.left)) {
                    Settled.Left -> LineOffer.Ended
                    Settled.Crowded -> LineOffer.Crowded
                    Settled.Stays, Settled.NotHere -> LineOffer.Kept
                }
        }
    }

    /** Any thread, once: the connection of [ticket] ended with [left] for whoever reads it. */
    fun ends(
        ticket: LineTicket<E>,
        left: LeftUnread,
    ): Settled {
        ticket.arrivals.over()
        return when (val stood = ticket.ends(left)) {
            is Stand.At -> settled(stood.place, stood.held, left)
            is Stand.NotYet, is Stand.Over -> Settled.NotHere
        }
    }

    /** Waits for the oldest one and gives it to [got]; [over] once this is closed and everything was taken. A caller that is cancelled takes none. */
    suspend inline fun <R> next(
        got: (E) -> R,
        over: () -> R,
    ): R {
        while (true) {
            val place = places.next(got = { it }, over = { return over() })
            when (val held = taken(place)) {
                is Held.One -> return got(held.element)
                is Held.Nobody -> Unit
            }
        }
    }

    /**
     * [next], waiting at most until [until] on [clock]; [late] then. It takes outside the wait, so a time that is up as one comes loses nobody: that
     * one is answered, or waits on for the next call. One that is there is taken whatever is left of the time.
     */
    suspend inline fun <R> next(
        until: WaitEnd,
        clock: Clock,
        got: (E) -> R,
        over: () -> R,
        late: () -> R,
    ): R {
        while (true) {
            // Read before the look: whatever came while there was time is found by it.
            val left = until.left(clock)
            val found =
                places.nextNow(
                    got = { place ->
                        when (val held = taken(place)) {
                            is Held.One -> return got(held.element)
                            is Held.Nobody -> LineLook.Again
                        }
                    },
                    over = { return over() },
                    none = { LineLook.Nothing },
                )
            when (found) {
                LineLook.Again -> Unit
                LineLook.Nothing -> {
                    if (left == Duration.ZERO) return late()
                    clock.within(left, { }) { places.awaitReady() }
                }
            }
        }
    }

    /** Nothing is offered any more; what waits can still be taken. */
    fun close() {
        places.close()
        vacant.close()
        while (true) vacant.poll({ }) { break }
    }

    /** Gives each one that waits to [each]. It does not wait. */
    fun drain(each: (E) -> Unit) {
        while (true) {
            when (val held = taken(places.poll({ it }) { return })) {
                is Held.One -> each(held.element)
                is Held.Nobody -> Unit
            }
        }
    }

    private fun reserved(): LineRoom {
        while (true) {
            val now = count.load()
            if (now >= length.connections) return LineRoom.Full
            if (count.compareAndSet(now, now + 1)) return LineRoom.Free
        }
    }

    private fun released() {
        count.decrementAndFetch().let { }
    }

    private fun place(held: Held.One<E>): Given<E> {
        while (true) {
            val left = vacant.poll({ it }) { break }
            if (left.changes(Held.Nobody, held)) return Given.At(left)
        }
        val place = Place<E>(held)
        return when (places.offer(place)) {
            Offered.Kept -> Given.At(place).also { made.increment() }
            Offered.Closed -> Given.Closed
        }
    }

    private fun taken(place: Place<E>): Held<E> {
        made.decrement()
        return place.spent().also {
            when (it) {
                is Held.One -> {
                    released()
                    when (val holds = it.holds) {
                        is PlaceHolds.Open -> holds.arrivals.over()
                        is PlaceHolds.Unread -> ended.gives(holds.bytes)
                    }
                }
                is Held.Nobody -> Unit
            }
        }
    }

    /** One that ended is in [place]: it stays with what is [left] while there is room for that, and leaves otherwise. */
    private fun settled(
        place: Place<E>,
        held: Held.One<E>,
        left: LeftUnread,
    ): Settled =
        when (left) {
            is LeftUnread.Nothing -> vacated(place, held, Settled.Left)
            is LeftUnread.Held ->
                when (ended.takes(left.bytes)) {
                    LineRoom.Full -> vacated(place, held, Settled.Crowded)
                    LineRoom.Free ->
                        if (place.changes(held, Held.One(held.element, PlaceHolds.Unread(left.bytes)))) {
                            Settled.Stays
                        } else {
                            ended.gives(left.bytes)
                            Settled.NotHere
                        }
                }
        }

    /** [why] it left, unless a taker came first. */
    private fun vacated(
        place: Place<E>,
        held: Held.One<E>,
        why: Settled,
    ): Settled {
        if (!place.changes(held, Held.Nobody)) return Settled.NotHere
        // Before the count goes down: whoever comes for the room finds the place. A closed line gets no newcomer for it.
        when (vacant.offer(place)) {
            Offered.Kept, Offered.Closed -> Unit
        }
        released()
        return why
    }
}

/** What a look at the line found: a place whose connection had left, so that there may be another, or nothing. */
internal enum class LineLook { Again, Nothing }

/** What became of an offer. */
internal enum class LineOffer {
    /** It waits for an accept, or one has it. */
    Kept,

    /** As many as the server keeps wait already. */
    Full,

    /** Nobody accepts any more. */
    Closed,

    /** It ended before it came here, with nothing to read. */
    Ended,

    /** It ended before it came here, and those that ended hold as much as they may. */
    Crowded,
}

/** What became of one that ended. */
internal enum class Settled {
    /** It holds something to read, and waits on for an accept. */
    Stays,

    /** It waited, held nothing to read and left: it is its caller's again. */
    Left,

    /** It waited and left with what it held, as those that ended hold as much as they may: it is its caller's again. */
    Crowded,

    /** It did not wait here: an accept has it, or it was not offered yet. */
    NotHere,
}

/** Where one connection is with respect to the line: made with it, so that its end finds its place. */
@Published
internal class LineTicket<E : Any>(
    val arrivals: WaitingBytes,
) {
    private val stand = AtomicReference<Stand<E>>(Stand.NotYet)

    fun stands(
        place: Place<E>,
        held: Held.One<E>,
    ): Stood {
        while (true) {
            when (val now = stand.load()) {
                is Stand.Over -> return Stood.EndedBefore(now.left)
                is Stand.At -> return Stood.Here
                is Stand.NotYet -> if (stand.compareAndSet(now, Stand.At(place, held))) return Stood.Here
            }
        }
    }

    fun ends(left: LeftUnread): Stand<E> = stand.exchange(Stand.Over(left))
}

internal sealed interface Stood {
    data object Here : Stood

    /** Its connection ended with [left] before it was offered. */
    class EndedBefore(
        val left: LeftUnread,
    ) : Stood
}

internal sealed interface Stand<out E : Any> {
    data object NotYet : Stand<Nothing>

    class At<E : Any>(
        val place: Place<E>,
        val held: Held.One<E>,
    ) : Stand<E>

    /** Its connection ended with [left]. */
    class Over(
        val left: LeftUnread,
    ) : Stand<Nothing>
}

/** One place in the line. It is in the line once, and is [spent] when a taker has come to it. */
@Published
internal class Place<E : Any>(
    held: Held.One<E>,
) {
    private val content = AtomicReference<PlaceContent<E>>(held)

    fun changes(
        from: Held<E>,
        to: Held<E>,
    ): Boolean = content.compareAndSet(from, to)

    /** The taker's, once: who was in it. */
    fun spent(): Held<E> =
        when (val was = content.exchange(PlaceContent.Spent)) {
            is Held -> was
            is PlaceContent.Spent -> Held.Nobody
        }
}

internal sealed interface PlaceContent<out E : Any> {
    /** A taker has come past. */
    data object Spent : PlaceContent<Nothing>
}

internal sealed interface Held<out E : Any> : PlaceContent<E> {
    class One<E : Any>(
        val element: E,
        val holds: PlaceHolds,
    ) : Held<E>

    data object Nobody : Held<Nothing>
}

/** What one that waits holds. */
internal sealed interface PlaceHolds {
    /** It is open: what arrives for it is counted in [arrivals]. */
    class Open(
        val arrivals: WaitingBytes,
    ) : PlaceHolds

    /** It ended with [bytes] that nobody read. */
    class Unread(
        val bytes: Long,
    ) : PlaceHolds
}

/** The place one that is offered got. */
private sealed interface Given<out E : Any> {
    class At<E : Any>(
        val place: Place<E>,
    ) : Given<E>

    data object Closed : Given<Nothing>
}
