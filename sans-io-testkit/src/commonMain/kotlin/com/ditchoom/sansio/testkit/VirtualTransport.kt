package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.DueNotAhead
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.LinkTurn
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionClosed
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Watch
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
 * Several sessions may share one transport (a client's pool of connections): their dials wait in the order they were
 * made, and [open] and [refuse] answer the oldest.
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
    /**
     * Where the session's bytes are made: a test that holds a protocol to no copies passes a strict factory here, so an
     * encode into any other memory shows.
     */
    override val memory: BufferFactory = BufferFactory.managed(),
) : Transport {
    /** A transport of [LinkInfo.ByteStream] links with a 64 KiB bound. */
    public constructor(clock: VirtualClock) : this(clock, LinkInfo.ByteStream, DEFAULT_BOUND)

    /** A transport of [LinkInfo.ByteStream] links with a 64 KiB bound, whose bytes are made in [memory]. */
    public constructor(clock: VirtualClock, memory: BufferFactory) : this(clock, LinkInfo.ByteStream, DEFAULT_BOUND, memory)

    override fun disclosure(chosen: Disclosure): Disclosure = Disclosure.Everything

    /**
     * Whether the sessions run here keep their replay inputs: a test sets it (`Replaying.of(recorder, clock, memory)`) before it
     * starts the session. Off by default.
     */
    public var replaying: Replaying = Replaying.Off

    override fun replay(): Replaying = replaying

    /** Told how each dial of a session run here was over, when it was: a replay hears that its session left a link. */
    internal var dialOver: (Failure) -> Unit = {}

    /** What runs the giving up of a dial whose session closed: at once, unless a replay says when. */
    internal var givesUp: (() -> Unit) -> Unit = { it() }

    @OptIn(InternalSansIoApi::class)
    private val turn =
        object : LinkTurn {
            override fun up() = Unit

            override fun over(end: Failure) = dialOver(end)
        }

    override fun link(session: Driven): LinkTurn = turn

    /**
     * Where the facts of the sessions run here go: a test sets what a config's `observe` made (`config.watch`) before it starts the
     * session, to see the observer and the replay recording of one run side by side. [Watch.Off] by default.
     */
    public var watching: Watch = Watch.Off

    override fun watch(): Watch = watching

    /** Throws [mistake]: the session ends with it, and so does the test that reads how it ended. */
    override fun misused(mistake: DueNotAhead): Unit = throw mistake

    private val dialling = ArrayDeque<Dial>()
    private var opened: Opened = Opened.Never

    /** Every link opened and not yet ended: a pool's connections all live at once, and time passes for each. */
    private val live = ArrayList<MachineHarness>()

    /** How many times the session has dialled. */
    public var dials: Int = 0
        private set

    /** How many dials wait for [open] or [refuse]. */
    public val waiting: Int get() = dialling.size

    /**
     * The link the last [open] made, live or ended.
     *
     * @throws NoLinkOpened when no dial was opened yet.
     */
    public val link: MachineHarness
        get() =
            when (val o = opened) {
                Opened.Never -> throw NoLinkOpened()
                is Opened.Link -> o.harness
            }

    private lateinit var heard: Redial

    /** Runs at the start of every wait for a redial, before the session sleeps: where a test makes a change land just before it. */
    public var atIdle: (Redial) -> Unit = {}

    /**
     * The session's [Redial], as the last wait showed it.
     *
     * @throws NoLinkOpened when the session never waited to dial again.
     */
    public val redial: Redial get() = if (::heard.isInitialized) heard else throw NoLinkOpened()

    /** A session that waits for its plan's time dials now, as after a hint of its network. */
    internal fun dialNow() {
        if (::heard.isInitialized) heard.dialNow()
    }

    override suspend fun idle(
        until: Nanos,
        redial: Redial,
    ) {
        heard = redial
        atIdle(redial)
        clock.sleepUntil(until, redial)
    }

    override suspend fun run(session: Driven): Failure =
        suspendCoroutine { continuation ->
            dials++
            val dial = Dial(session, continuation)
            dialling.addLast(dial)
            // A session closed while this dial waits gives it up, as a real transport's.
            session.whenAbandoned { givesUp { if (dialling.remove(dial)) continuation.resume(End.WeFinished) } }
        }

    /**
     * Opens the oldest waiting dial with ample room: the session's machine (or its carrier) is reached and its first `onFlush`
     * runs. Answers the link.
     *
     * @throws NoDialWaiting when the session is not dialling.
     */
    public fun open(): MachineHarness = open(Int.MAX_VALUE)

    /** As [open], with [room] bytes of room at first. */
    public fun open(room: Int): MachineHarness {
        val dial = take()
        val h = MachineHarness(dial.driven, clock, bound, bound)
        opened = Opened.Link(h)
        live.add(h)
        h.onEnded = { end ->
            live.remove(h)
            dial.done.resume(end)
        }
        dial.driven.opened(info, LaneWake { h.wakeTurn() }, clock.now())
        h.room(room)
        return h
    }

    /**
     * Ends the oldest waiting dial with [end] before any link: refused, unreachable, a handshake that never completed.
     *
     * @throws NoDialWaiting when the session is not dialling.
     */
    public fun refuse(end: Failure) {
        take().done.resume(end)
    }

    /**
     * Moves the clock by [nanos]: a sleeping session wakes (and may dial), and every live link whose machine asked to be
     * woken by then has its turn, the oldest first.
     */
    public fun advance(nanos: Long) {
        clock.advance(nanos)
        for (h in live.toList()) h.wakeIfDue()
    }

    /**
     * Takes the oldest waiting dial as a link the replay drives call by call, as a pump does (not turn by turn, as [open]): the
     * session's [Driven] is called with what the recording says, and the dial answers when the replay says.
     */
    internal fun takeReplayLink(credits: MutableList<Credit>): ReplayLink {
        val dial = take()
        return ReplayLink(dial.driven, memory, dial.done, credits)
    }

    private fun take(): Dial = dialling.removeFirstOrNull() ?: throw NoDialWaiting()

    override fun toString(): String = "VirtualTransport($info, $dials dials)"

    private class Dial(
        val driven: Driven,
        val done: Continuation<Failure>,
    )

    /** The last link opened, if any. */
    private sealed interface Opened {
        object Never : Opened

        class Link(
            val harness: MachineHarness,
        ) : Opened
    }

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
public fun Session.startOn(transport: VirtualTransport): VirtualRun {
    val run = VirtualRun()
    suspend { runOn(transport) }.startCoroutine(Continuation(EmptyCoroutineContext) { run.state = RunState.Over(it) })
    return run
}

/** A session started by [startOn]. */
public class VirtualRun internal constructor() {
    internal var state: RunState = RunState.Running

    /** Whether `runOn` has returned (or thrown). */
    public val isOver: Boolean get() = state is RunState.Over

    /**
     * How the session ended; rethrows what `runOn` threw.
     *
     * @throws SessionStillRunning while it runs.
     */
    public val closed: SessionClosed
        get() =
            when (val s = state) {
                RunState.Running -> throw SessionStillRunning()
                is RunState.Over -> s.result.getOrThrow()
            }

    override fun toString(): String =
        when (val s = state) {
            RunState.Running -> "VirtualRun(running)"
            is RunState.Over -> "VirtualRun(${s.result})"
        }
}

/** A started session runs, then is over with what `runOn` answered or threw. */
internal sealed interface RunState {
    object Running : RunState

    class Over(
        val result: Result<SessionClosed>,
    ) : RunState
}
