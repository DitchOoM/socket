package com.ditchoom.sansio

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.Failure
import kotlin.coroutines.CoroutineContext

/**
 * A protocol over one ordered byte stream. Confined: its session calls it from one place at a time. No I/O, no clock,
 * no suspension; a machine must not block or call user code.
 *
 * The rules every machine meets (the test kit's `ContractSuite` checks them):
 * 1. Inbound is read-forward: what [onBytes] leaves unread is offered again with the next bytes, honouring
 *    [Want.atLeast]. A machine never keeps a copy of a partial frame, and refuses a frame larger than its limit from the
 *    frame's header, before any of its body is held.
 * 2. Payloads are pieces, handed up as they arrive. [Mark.Finished] inside a frame is
 *    [End.Truncated].
 * 3. Output has one path: [onFlush] writes what is owed; everything else only records it.
 * 4. [Want.Hold] is only for waits that library code ends, never for user code. A wait on user code answers
 *    [Want.More], and the flush that sees it end answers [Next.Reoffer] when bytes were left unread. The held bytes are offered
 *    again after the next flush; if that flush could not relieve the hold (nothing read, nothing written, the outlet full) the host waits
 *    for an event or the machine's own deadline instead of offering them again at once, so a hold on a full outlet needs a deadline.
 * 5. Time is an argument: deadlines are [Next.wakeAt] and the `now` of the next call. Any inbound byte is proof of life.
 * 6. Nothing allocates per byte, per frame, per turn or per operation in steady state.
 *
 * A protocol author or a test kit on top of this library implements this interface (every protocol has its own machine), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalSansIoApi
@MustUseReturnValues
public interface Machine {
    /**
     * Bytes arrived. Read forward from [Inlet.bytes] what you can use; its position on return says how much. The rest is
     * offered again. [mark] is the boundary at the end of the offered bytes.
     */
    public fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want

    /**
     * Write what you owe. Called first when the stream opens, then after every turn, when room appears, when an operation
     * ran, when a place settled, when a slice kept with a [Credit] was released, and at the time you last answered. The
     * only place output is written.
     */
    public fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next

    /** The stream below is over. Called once, last. */
    public fun onEnd(
        end: Failure,
        now: Nanos,
    )
}

/**
 * The bytes offered to [Machine.onBytes].
 *
 * A protocol author or a test kit on top of this library implements this interface (a protocol that reads bytes in place), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalSansIoApi
@MustUseReturnValues
public interface Inlet {
    /** The lent bytes, from the first unread one. Valid for this call only. */
    public val bytes: ReadBuffer

    /**
     * Keeps the next [length] lent bytes past this call without copying, and advances [bytes] over them. The segments
     * count against the session's held-bytes bound until they are closed or given away; whoever holds them does so
     * exactly once, on any thread.
     */
    public fun keep(length: Int): ByteSegments

    /**
     * As [keep], and when the segments' runs come back their [length] is added to [credit] and the lane is woken, so the
     * next [Machine.onFlush] can `take` it: for flow control that follows what the holder let go of, not what it was
     * handed.
     */
    public fun keep(
        length: Int,
        credit: Credit,
    ): ByteSegments

    /**
     * As [keep] with a [credit], for a flow whose reader may stand still while others go on: a host that is short of memory may move the
     * bytes of such a reader ([backlog]) together, so they do not keep what the others were sent. It answers the first of the [length]
     * bytes, at least one and as many as it says ([ByteSegments.size]), and [bytes] stands behind them: ask again for the rest.
     */
    @InternalSansIoApi
    public fun keep(
        length: Int,
        credit: Credit,
        backlog: Backlog,
    ): ByteSegments = keep(length, credit)

    /**
     * Takes up to [length] bytes of a flow whose reader has many pieces before it and which come in very small ones, and answers how many: they
     * lie with those taken before and are one piece once [Backlog.isDue] says so ([Backlog.handUp]), or the machine has another to keep. 0 when
     * the host takes none: then [keep] them. A piece is an object however small, and a link that waits until some are read stops every flow.
     */
    @InternalSansIoApi
    public fun gather(
        length: Int,
        backlog: Backlog,
    ): Int = 0

    /**
     * As [keep], for a reader outside the machine that takes piece by piece: a host may read no more while too many of them are unread, each
     * being an object however few bytes it has. Not for pieces the machine itself collects until more has come.
     */
    @InternalSansIoApi
    public fun keepForReader(length: Int): ByteSegments = keep(length)

    /**
     * The lent bytes from index [from] until [to] of [bytes] are a secret (what a server sent to sign in with): a recording has `x` in
     * their place, as many as they are. Say it in the call that reads them, before it returns; the machine reads them as they came.
     */
    public fun readSecret(
        from: Int,
        to: Int,
    ) {
    }

    /**
     * The lent bytes from index [from] until [to] may hold a secret the machine cannot find yet (a compressed head that is not whole): a
     * recording has `x` in their place from now on, so one that ends here shows nothing. Those of them the machine leaves unread are
     * offered again, and are then as they came until it says so again. Of those it read, [reveal] says what the recording has instead.
     */
    public fun withhold(
        from: Int,
        to: Int,
    ) {
    }

    /**
     * What a recording has for every byte [withhold] took that the machine read since the last [reveal], in their order: the bytes of
     * [shown] from index [from], as many as were withheld, its secrets replaced. A replay's machine reads these in their place.
     */
    public fun reveal(
        shown: ReadBuffer,
        from: Int,
    ) {
    }
}

/**
 * Where [Machine.onFlush] writes.
 *
 * A protocol author or a test kit on top of this library implements this interface (a protocol that lends its output), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalSansIoApi
public interface Outlet {
    /**
     * Whether this side has stopped reading because every receive chunk is held by whoever kept bytes of them ([Inlet.keep]): nothing the
     * peer sends arrives until one comes back. A wait of the machine's for the peer's bytes does not run meanwhile; the lane runs a flush
     * when this turns true and another when it turns false. False for an outlet that cannot tell. It decides what a machine does, so a turn in which
     * it is true is in the recording ([ReadsStarved]) and a replay says it again; an outlet that wraps another passes it on.
     */
    public val readsStarved: Boolean get() = false

    /** Room lent until the next call on this outlet. Its `remaining()` is the room now; zero means full. */
    public fun buffer(): WriteBuffer

    /** Ends the unit written since the last cut: [Mark.EndOfMessage] for a message boundary, [Mark.Finished] for our orderly end. */
    public fun cut(mark: Mark)

    /**
     * Links owned bytes behind what was written, by reference where the link can, and cuts with [mark]. [Put.Taken]
     * takes [body] over (the outlet closes it once the link is done with its runs); [Put.Full] changes nothing and
     * leaves [body] with the caller. Never partial.
     */
    public fun link(
        body: ByteSegments,
        mark: Mark,
    ): Put

    /**
     * The bytes of [buffer] from index [from] until [to], just written there, are a secret (a password): a recording has `x` in their
     * place, in what it keeps and in what it sums, so nothing in it depends on them. They are sent as written. Their number stays
     * visible: it is in what the turn wrote, and in the length the protocol itself writes before them.
     */
    public fun wroteSecret(
        from: Int,
        to: Int,
    ) {
    }

    /**
     * As [wroteSecret], for a secret whose stand-in must say more than its length: a recording has the bytes of [shown] from index [at]
     * in the place of those written, and what a replay writes must be these. They are read before this returns.
     */
    public fun wroteAs(
        from: Int,
        to: Int,
        shown: ReadBuffer,
        at: Int,
    ) {
    }
}

/** A layer that carries another machine in its payload (WebSocket, later an HTTP tunnel body). A reusable value. */
@ExperimentalSansIoApi
@MustUseReturnValues
public fun interface Carrier {
    /**
     * A new machine that carries [above] on one link; calling it twice gives two machines. [wake] runs that link's next
     * turn: what a carrier passes to [Credit.released] when [above] kept bytes the carrier itself holds with a [Credit].
     */
    public fun carry(
        above: Machine,
        wake: LaneWake,
    ): Machine
}

/**
 * The one clock a transport's pump reads. Readings are monotonic and never negative.
 *
 * An app implements this interface (its own time source, a held clock in its tests), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalSansIoApi
public interface Clock {
    public fun now(): Nanos

    /** Returns once [now] has reached [time]. */
    public suspend fun sleepUntil(time: Nanos)

    /**
     * Wakes [wake] once, when [now] has reached [time], unless the answer is cancelled first. [on] is the context of the session that
     * asks: a clock that sleeps on a dispatcher sleeps on that one. A wake that comes in spite of a cancel does no harm.
     *
     * This default sleeps in a coroutine that a cancel silences but does not end: it is there until [time]. A clock that can drop a
     * timer overrides it.
     */
    public fun wakeAt(
        time: Nanos,
        on: CoroutineContext,
        wake: LaneWake,
    ): OneShot = SleepingShot(this, time, on, wake)
}
