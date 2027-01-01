package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoop
import com.ditchoom.io.LateLoopSink
import com.ditchoom.io.LateLoops
import com.ditchoom.io.LookClock
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.incrementAndFetch

/** Work handed to a [ChannelLoop]: runs once on the loop, or is told the loop stopped. A reused task allocates nothing and queues at most once. */
@InternalIoApi
abstract class LoopTask : ReusableInboxItem<LoopTask>() {
    /** On the loop thread. */
    abstract fun run(loop: ChannelLoop)

    /** The loop had stopped with [end]: called instead of [run], on the thread that handed the task over or the loop's. */
    abstract fun gone(end: LoopStopped)

    final override fun self(): LoopTask = this
}

/** A channel a [ChannelLoop] watches. Both calls are on the loop thread and must not throw. */
@InternalIoApi
interface ChannelSeat {
    /** The channel is ready for [ops] ([Ops] bits). */
    fun ready(ops: Int)

    /** The loop stopped under the channel with [end]; nothing will be ready again. */
    fun loopStopped(end: LoopStopped)

    /** The loop ran a deadline over its bound late ([report]): told to every seat at once, once a pass, on the loop. Must not throw. */
    fun loopLate(report: LateLoop) = Unit
}

/** Why a [ChannelLoop] stopped: its selector or a pass failed with [cause]. */
@InternalIoApi
class LoopStopped(
    val cause: Throwable,
)

/** A loop's seat table entry. */
private sealed interface Slot {
    data object Vacant : Slot

    class Held(
        val seat: ChannelSeat,
    ) : Slot
}

/** Whether a loop still runs passes. */
private sealed interface Run {
    data object Running : Run

    class Stopped(
        val end: LoopStopped,
    ) : Run
}

/**
 * One owned platform thread (never a virtual thread: `Selector.select()` pins its carrier) that runs, in turn, the work
 * handed to it ([submit]), the deadlines armed on its [port] and the readiness of the channels seated on it. Other
 * threads reach it only through [port], which wakes it at most once per sleep. A channel is seated with [attach] and its
 * readiness goes to its [ChannelSeat]; the seat sets the key's interest itself, on the loop.
 *
 * A pass that throws stops the loop: every seat and every task still queued is told [LoopStopped], and the group hands
 * out a new loop in its place.
 */
@LoopOnly
@InternalIoApi
class ChannelLoop internal constructor(
    val name: String,
    private val poller: SeatPoller,
    /** The loop's clock; a seat times its own work with it. */
    val clock: LoopClock,
    /** A deadline or a pass this long late is reported ([LateLoops]) and told to the seats; a test says a shorter one. */
    private val lateBoundNanos: Long = LateLoops.BOUND_NANOS,
    recorder: LoopRecorder = LoopRecorder(),
    looks: LookClock = LookClock.Process,
    threadOf: (String, Runnable) -> LoopThread = ::LoopThread,
) : Runnable {
    constructor(name: String) : this(name, newSeatPoller(), LoopClock.System)

    internal constructor(name: String, clock: LoopClock, lateBoundNanos: Long) : this(name, newSeatPoller(), clock, lateBoundNanos)

    internal constructor(name: String, poller: SeatPoller) : this(name, poller, LoopClock.System)

    internal constructor(name: String, clock: LoopClock) : this(name, newSeatPoller(), clock)

    private val wakeCount = AtomicLong(0L)

    /** Any thread: work, deadlines, pokes. */
    val port: LoopPort<LoopTask, LoopStopped> =
        LoopPort(
            poller,
            { wakeCount.incrementAndFetch().let { } },
            Tasks(this),
            name,
            LateLoopSink { tellSeatsLate(it) },
            lateBoundNanos,
            { now() },
            recorder,
            looks,
        )

    private val ready = ReadyTokens(READY_TOKENS)
    private var seats = Array<Slot>(INITIAL_SEATS) { Slot.Vacant }
    private var free = IntArray(INITIAL_SEATS) { INITIAL_SEATS - 1 - it }
    private var freeCount = INITIAL_SEATS
    private val run = AtomicReference<Run>(Run.Running)
    private val thread = threadOf(name, this)

    /** Any thread: the loop's clock now. */
    fun now(): Nanos = Nanos(clock.nanos())

    /** Loop thread only: how long the last pass worked before it went to wait, and when it began to wait (the loop's clock). */
    private var lastWorkNanos = 0L
    private var waitBeganNanos = 0L

    /**
     * Loop thread, from a seat's `ready`: when a seat that is ready at [now] (a reading of the loop's clock) could first have been
     * seen. A wait that returned at once found its readiness during the pass's work, so it was there since that work began; a
     * wait that slept until [now] had nobody to be late for.
     */
    fun readySince(now: Long): Long = if (now - waitBeganNanos <= IMMEDIATE_WAIT_NANOS) waitBeganNanos - lastWorkNanos else now

    /** Any thread: how late this loop runs its deadlines and how long its pass in progress has run. */
    fun lateness(): LoopLateness = port.lateness(Nanos(clock.nanos()))

    /** Times a thread other than the loop ended its wait. */
    val wakes: Long get() = wakeCount.load()

    /** False once the loop has stopped. */
    val isRunning: Boolean get() = run.load() === Run.Running

    val onLoop: Boolean get() = thread.isCurrent()

    /** What [start] came to. */
    sealed interface Start {
        data object Started : Start

        /** The system gave no thread, for [why]: the loop is stopped. */
        class NoThread(
            val why: Throwable,
        ) : Start
    }

    /** Starts the thread; called once, by the group that made the loop. */
    fun start(): Start =
        try {
            thread.start()
            Start.Started
        } catch (none: Throwable) {
            // Others may have the loop from the group already: what they hand to it is answered, as on any stopped loop.
            stop(LoopStopped(none))
            Start.NoThread(none)
        }

    /** Any thread. Runs [task] on the loop, or tells it the loop stopped. */
    fun submit(task: LoopTask) = port.submit(task)

    /** Its run does nothing: the select that ends the pass it runs in is the work. One for all seats, in the inbox at most once. */
    private val sweep =
        object : LoopTask() {
            override fun run(loop: ChannelLoop) = Unit

            override fun gone(end: LoopStopped) = Unit
        }

    private val held = HeldWakes()

    /**
     * Loop thread. Wakes [caller] off this thread. From a seat's [ChannelSeat.ready] the wake leaves once the loop has been at the other
     * channels that are ready with it ([HeldWakes]); from anywhere else, at once.
     */
    fun wake(caller: CancellableContinuation<Unit>) = held.wake(caller)

    /** Loop thread, from a seat's [ChannelSeat.ready] that took long: the callers held until now wait no longer for the rest of the turn. */
    fun wakeHeld() = held.handOn()

    /** Any thread. The loop selects once more after this call, whichever thread made it and however many did at once. */
    fun selectAgain() = submit(sweep)

    /** Loop thread. Seats [socket] (non-blocking) with interest [ops] ([Ops] bits); its readiness goes to [seat]. */
    fun attach(
        socket: SocketRef,
        ops: Int,
        seat: ChannelSeat,
    ): SeatKey {
        if (freeCount == 0) grow()
        val token = free[freeCount - 1]
        // Registered first: a channel the selector refuses (closed) takes no token. Nothing is selected before the
        // seat is in place, because only this thread selects.
        val key = poller.seat(socket, ops, token)
        freeCount--
        seats[token] = Slot.Held(seat)
        return key
    }

    /** Loop thread. Unseats the socket of [key]; its key is cancelled and its token free for the next. */
    fun detach(key: SeatKey): OffThePoller {
        val token = poller.unseat(key)
        vacate(token)
        return OffThePoller(token)
    }

    /** For a socket that was never seated here and will not be. */
    fun neverSeated(): OffThePoller = OffThePoller(NO_TOKEN)

    private fun vacate(token: Int) {
        seats[token] = Slot.Vacant
        free[freeCount++] = token
    }

    private fun grow() {
        val size = seats.size
        seats = Array(size * 2) { if (it < size) seats[it] else Slot.Vacant }
        free = IntArray(size * 2).also { for (i in 0 until size) it[i] = size * 2 - 1 - i }
        freeCount = size
    }

    override fun run() {
        val listed = LateLoops.register(PortGauge(name, port) { now() })
        try {
            port.started(now())
            while (true) pass()
        } catch (failure: Throwable) {
            port.threw()
            try {
                stop(LoopStopped(failure))
            } finally {
                if (failure is Error) reportOnThisThread(failure)
            }
        } finally {
            listed.stopped()
        }
    }

    /** When the seats' callbacks of the last wait began (the loop's clock), or [NO_CALLBACKS]: the next pass says how long they ran. */
    private var callbacksBegan = NO_CALLBACKS

    /** Loop thread, from a deadline that ran [report]'s time late: every seat is told once, each shielded from the others. */
    private fun tellSeatsLate(report: LateLoop) {
        for (slot in seats) {
            if (slot is Slot.Held) {
                try {
                    slot.seat.loopLate(report)
                } catch (failure: Throwable) {
                    reportOnThisThread(failure)
                }
            }
        }
    }

    /** The seats' callbacks of the last wait, and the pass's own work, are each one stretch of the loop's thread: one over the bound is reported. */
    private fun judgeStretch(ranNanos: Long) {
        if (ranNanos > lateBoundNanos) {
            LateLoops.passRanLong(name, ranNanos, port.passesBegun(), lateBoundNanos)?.let { LateLoops.report(it) }
        }
    }

    private fun pass() {
        val began = Nanos(clock.nanos())
        if (callbacksBegan != NO_CALLBACKS) {
            judgeStretch(began.value - callbacksBegan)
            callbacksBegan = NO_CALLBACKS
        }
        port.fireDue(began)
        port.runWork()
        // Read again after the work: a sleep measured from the pass's start would oversleep every deadline by it.
        val now = Nanos(clock.nanos())
        port.endPass()
        judgeStretch(now.value - began.value)
        // One reading for the sleep the port publishes and the wait: a deadline disarmed between two readings would
        // leave the loop waiting past the time the port tells arming threads it wakes at, and a later arming not wake it.
        val next = port.nextDue(now)
        lastWorkNanos = now.value - began.value
        waitBeganNanos = now.value
        val cause =
            when (port.beginSleep(next)) {
                SleepPlan.Await -> poller.await(next, ready, now)
                // Work arrived meanwhile: look at the channels without waiting, so a steady stream of work starves no reads.
                SleepPlan.Skip -> poller.await(NextDue.at(now.value), ready, now)
            }
        port.endSleep()
        if (ready.count > 0) {
            // The seats' callbacks run on this thread too, outside the pass the work ran in: a gauge sees them as a stretch of their own.
            callbacksBegan = clock.nanos()
            port.passBegan(Nanos(callbacksBegan))
            port.waited(ready, cause, Nanos(callbacksBegan))
        } else {
            // The next pass reads the clock at once: the wait's end is told with the reading it began with.
            port.waited(ready, cause, now)
        }
        held.during {
            for (i in 0 until ready.count) {
                when (val slot = seats[ready.tokenAt(i)]) {
                    is Slot.Held -> {
                        port.serves(SeatNumber.of(ready.tokenAt(i)), ready.opsAt(i), ready.count - 1 - i)
                        slot.seat.ready(ready.opsAt(i))
                    }
                    // Vacated earlier in this pass: its key was cancelled, and the next select drops it.
                    Slot.Vacant -> Unit
                }
            }
        }
        port.endPass()
    }

    /** Every seat is told, every task still queued is handed back, and the selector closes, whatever throws on the way. */
    private fun stop(end: LoopStopped) {
        run.store(Run.Stopped(end))
        try {
            for (slot in seats) {
                when (slot) {
                    is Slot.Held -> tellStopped(slot.seat, end)
                    Slot.Vacant -> Unit
                }
            }
        } finally {
            try {
                port.stop(end)
            } finally {
                poller.close()
            }
        }
    }

    /** A seat must not throw here; one that does is reported, and the next seat is still told. */
    private fun tellStopped(
        seat: ChannelSeat,
        end: LoopStopped,
    ) {
        try {
            seat.loopStopped(end)
        } catch (failure: Throwable) {
            reportOnThisThread(failure)
        }
    }

    /** A loop that was made and never started (it lost the race for its group's slot): its selector closes. */
    internal fun discard() = poller.close()

    private class Tasks(
        private val loop: ChannelLoop,
    ) : PortWork<LoopTask, LoopStopped> {
        override fun run(
            work: LoopTask,
            port: LoopPort<LoopTask, LoopStopped>,
        ) = work.run(loop)

        override fun gone(
            work: LoopTask,
            end: LoopStopped,
        ) = work.gone(end)
    }

    private companion object {
        const val READY_TOKENS = 1024

        /** A wait that returned within this of beginning did not sleep: what it reported was ready already. */
        const val IMMEDIATE_WAIT_NANOS = 50_000L
        const val INITIAL_SEATS = 64
        const val NO_CALLBACKS = Long.MIN_VALUE
        const val NO_TOKEN = -1
    }
}

/** The loop's clock: [System] everywhere but in a test that moves time on while a pass works. */
@InternalIoApi
fun interface LoopClock {
    fun nanos(): Long

    object System : LoopClock {
        override fun nanos(): Long = monotonicNanos()
    }
}
