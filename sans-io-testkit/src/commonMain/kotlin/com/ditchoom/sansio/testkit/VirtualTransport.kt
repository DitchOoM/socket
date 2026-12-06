package com.ditchoom.sansio.testkit

import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.End
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionClosed
import com.ditchoom.sansio.Transport
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine

/**
 * A [Transport] scripted by the test, for running a whole [Session] (its `runOn`, ops, reconnect plan and close) with
 * no network on a [VirtualClock]. Each dial waits for the test: [open] makes the link a [MachineHarness] the test then
 * feeds, grants room and ends as it likes, or [refuse] ends the dial before any link. When the link ends (the test ended
 * it, the machine aborted, both sides finished) the dial answers that end and the session goes on: its plan, its sleep
 * on [clock], the next dial. A lane wake (an op submitted, a place settled) runs the link's next turn at once, or after
 * the turn under way.
 *
 * Everything runs on the test's thread: start the session with [startOn], and every resume happens inside a call the
 * test makes. Confined to that thread; a wake from another thread is not supported.
 */
public class VirtualTransport(
    override val clock: VirtualClock,
    /** What each link offers its session. */
    private val info: LinkInfo,
    /** The most the layer below holds for the machine, and the output kept between takes, per link. */
    private val bound: Int,
) : Transport {
    /** A transport of [LinkInfo.ByteStream] links with a 64 KiB bound. */
    public constructor(clock: VirtualClock) : this(clock, LinkInfo.ByteStream, DEFAULT_BOUND)

    private var waiting: Dial? = null
    private var current: MachineHarness? = null

    /** How many times the session has dialled. */
    public var dials: Int = 0
        private set

    /**
     * The link the last [open] made, live or ended.
     *
     * @throws NoLinkOpened when no dial was opened yet.
     */
    public val link: MachineHarness get() = current ?: throw NoLinkOpened()

    override suspend fun run(session: Driven): End<*> =
        suspendCoroutine { continuation ->
            dials++
            waiting = Dial(session, continuation)
        }

    /**
     * Opens the waiting dial with ample room: the session's machine (or its carrier) is reached and its first `onFlush`
     * runs. Answers the link.
     *
     * @throws NoDialWaiting when the session is not dialling.
     */
    public fun open(): MachineHarness = open(Int.MAX_VALUE)

    /** As [open], with [room] bytes of room at first. */
    public fun open(room: Int): MachineHarness {
        val dial = waiting ?: throw NoDialWaiting()
        waiting = null
        val h = MachineHarness(dial.driven, clock, bound, bound)
        current = h
        h.onEnded = { end -> dial.done.resume(end) }
        dial.driven.opened(info, LaneWake { h.wakeTurn() }, clock.now())
        h.room(room)
        return h
    }

    /**
     * Ends the waiting dial with [end] before any link: refused, unreachable, a handshake that never completed.
     *
     * @throws NoDialWaiting when the session is not dialling.
     */
    public fun refuse(end: End<*>) {
        val dial = waiting ?: throw NoDialWaiting()
        waiting = null
        dial.done.resume(end)
    }

    /**
     * Moves the clock by [nanos]: a sleeping session wakes (and may dial), and a live link whose machine asked to be
     * woken by then has its turn.
     */
    public fun advance(nanos: Long) {
        val h = current
        if (h != null && !h.isEnded) h.advance(nanos) else clock.advance(nanos)
    }

    override fun toString(): String = "VirtualTransport($info, $dials dials)"

    private class Dial(
        val driven: Driven,
        val done: Continuation<End<*>>,
    )

    private companion object {
        const val DEFAULT_BOUND = 64 * 1024
    }
}

/** [VirtualTransport.open] or [VirtualTransport.refuse] was called while the session was not dialling. */
public class NoDialWaiting : IllegalStateException()

/** [VirtualTransport.link] was read before any dial was opened. */
public class NoLinkOpened : IllegalStateException()

/** [VirtualRun.closed] was read while the session still runs. */
public class SessionStillRunning : IllegalStateException()

/**
 * Starts `runOn(transport)` on the test's thread: it runs until it first waits (for a dial to be opened, or on the
 * clock), and goes on inside the test's later calls. Answers a handle on how it ended.
 */
public fun <C> Session<C>.startOn(transport: VirtualTransport): VirtualRun<C> {
    val run = VirtualRun<C>()
    suspend { runOn(transport) }.startCoroutine(Continuation(EmptyCoroutineContext) { run.result = it })
    return run
}

/** A session started by [startOn]. */
public class VirtualRun<C> internal constructor() {
    internal var result: Result<SessionClosed<C>>? = null

    /** Whether `runOn` has returned (or thrown). */
    public val isOver: Boolean get() = result != null

    /**
     * How the session ended; rethrows what `runOn` threw.
     *
     * @throws SessionStillRunning while it runs.
     */
    public val closed: SessionClosed<C> get() = (result ?: throw SessionStillRunning()).getOrThrow()

    override fun toString(): String = "VirtualRun(${result ?: "running"})"
}
