package com.ditchoom.socket.loop

import java.nio.channels.SelectableChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import java.util.function.Consumer

/** Work handed to a [ChannelLoop]: runs once on the loop, or is told the loop stopped. A reused task allocates nothing. */
@InternalSocketLoopApi
abstract class LoopTask : InboxItem<LoopTask>() {
    /** On the loop thread. */
    abstract fun run(loop: ChannelLoop)

    /** The loop had stopped with [end]: called instead of [run], on the thread that handed the task over or the loop's. */
    abstract fun gone(end: LoopStopped)

    final override fun self(): LoopTask = this
}

/** A channel a [ChannelLoop] watches. Both calls are on the loop thread and must not throw. */
@InternalSocketLoopApi
interface ChannelSeat {
    /** The channel is ready for [ops] (a [SelectionKey]'s ready ops). */
    fun ready(ops: Int)

    /** The loop stopped under the channel with [end]; nothing will be ready again. */
    fun loopStopped(end: LoopStopped)
}

/** Why a [ChannelLoop] stopped: its selector or a pass failed with [cause]. */
@InternalSocketLoopApi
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
@InternalSocketLoopApi
class ChannelLoop internal constructor(
    val name: String,
    readyOps: ReadyOps,
    private val clock: LoopClock,
) : Runnable {
    constructor(name: String) : this(name, ReadyOps.OfKey, LoopClock.System)

    internal constructor(name: String, readyOps: ReadyOps) : this(name, readyOps, LoopClock.System)

    internal constructor(name: String, clock: LoopClock) : this(name, ReadyOps.OfKey, clock)

    private val poller = SelectorPoller(selectedKeysOfThisRuntime(), readyOps)
    private val wakeCount = AtomicLong()

    /** Any thread: work, deadlines, pokes. */
    val port: LoopPort<LoopTask, LoopStopped> = LoopPort(poller, { wakeCount.incrementAndGet() }, Tasks(this))

    private val ready = ReadyTokens(READY_TOKENS)
    private var seats = Array<Slot>(INITIAL_SEATS) { Slot.Vacant }
    private var free = IntArray(INITIAL_SEATS) { INITIAL_SEATS - 1 - it }
    private var freeCount = INITIAL_SEATS
    private val run = AtomicReference<Run>(Run.Running)
    private val thread = Thread(this, name).apply { isDaemon = true }

    /** Times a thread other than the loop ended its wait. */
    val wakes: Long get() = wakeCount.get()

    /** False once the loop has stopped. */
    val isRunning: Boolean get() = run.get() === Run.Running

    val onLoop: Boolean get() = Thread.currentThread() === thread

    /** Starts the thread; called once, by the group that made the loop. */
    fun start() = thread.start()

    /** Any thread. Runs [task] on the loop, or tells it the loop stopped. */
    fun submit(task: LoopTask) = port.submit(task)

    /** Loop thread. Seats [channel] (non-blocking) with interest [ops]; its readiness goes to [seat]. */
    fun attach(
        channel: SelectableChannel,
        ops: Int,
        seat: ChannelSeat,
    ): SelectionKey {
        if (freeCount == 0) grow()
        val token = free[freeCount - 1]
        // Registered first: a channel the selector refuses (closed) takes no token. Nothing is selected before the
        // seat is in place, because only this thread selects.
        val key = poller.register(channel, ops, token)
        freeCount--
        seats[token] = Slot.Held(seat)
        return key
    }

    /** Loop thread. Unseats the channel of [key]; its key is cancelled and its token free for the next. */
    fun detach(key: SelectionKey) {
        key.cancel()
        vacate(poller.tokenOf(key))
    }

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
        try {
            while (true) pass()
        } catch (failure: Throwable) {
            try {
                stop(LoopStopped(failure))
            } finally {
                if (failure is Error) reportOnThisThread(failure)
            }
        }
    }

    private fun pass() {
        port.fireDue(Nanos(clock.nanos()))
        port.runWork()
        // Read again after the work: a sleep measured from the pass's start would oversleep every deadline by it.
        val now = Nanos(clock.nanos())
        when (port.beginSleep(port.nextDue(now))) {
            SleepPlan.Await -> poller.await(port.nextDue(now), ready, now)
            // Work arrived meanwhile: look at the channels without waiting, so a steady stream of work starves no reads.
            SleepPlan.Skip -> poller.await(NextDue.at(now.value), ready, now)
        }
        port.endSleep()
        for (i in 0 until ready.count) {
            when (val slot = seats[ready.tokenAt(i)]) {
                is Slot.Held -> slot.seat.ready(ready.opsAt(i))
                // Vacated earlier in this pass: its key was cancelled, and the next select drops it.
                Slot.Vacant -> Unit
            }
        }
    }

    /** Every seat is told, every task still queued is handed back, and the selector closes, whatever throws on the way. */
    private fun stop(end: LoopStopped) {
        run.set(Run.Stopped(end))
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
        const val INITIAL_SEATS = 64
    }
}

/**
 * [size] loops, each one owned platform thread, handed out round-robin and started on first use. A loop that stopped is
 * replaced the next time its place comes round. Threads are daemons, so a loop never keeps a process alive.
 */
@InternalSocketLoopApi
class ChannelLoopGroup internal constructor(
    size: Int,
    private val prefix: String,
    private val make: (String) -> ChannelLoop,
) {
    constructor(size: Int, prefix: String) : this(size, prefix, { ChannelLoop(it) })

    private val loops = AtomicReferenceArray<Slot2>(size.coerceIn(1, MAX_LOOPS))
    private val next = AtomicInteger()
    private val made = AtomicInteger()

    init {
        for (i in 0 until loops.length()) loops.set(i, Slot2.Empty)
    }

    /** How many loops the group spreads over. */
    val size: Int get() = loops.length()

    fun next(): ChannelLoop {
        // Masked, not floorMod: Math.floorMod(int, int) arrived in Android API 24.
        val index = (next.getAndIncrement() and Int.MAX_VALUE) % loops.length()
        while (true) {
            val seen = loops.get(index)
            if (seen is Slot2.Started && seen.loop.isRunning) return seen.loop
            val fresh = make("$prefix-${made.incrementAndGet()}")
            if (loops.compareAndSet(index, seen, Slot2.Started(fresh))) {
                fresh.start()
                return fresh
            }
            // Another caller filled the slot first: this loop never starts, and its selector must not outlive it.
            fresh.discard()
        }
    }

    private sealed interface Slot2 {
        data object Empty : Slot2

        class Started(
            val loop: ChannelLoop,
        ) : Slot2
    }

    companion object {
        /** The loops every TCP and UDP channel of this process is seated on: one set of threads for both. */
        val shared: ChannelLoopGroup by lazy { ChannelLoopGroup(defaultSize(), "socket-loop") }

        private const val MAX_LOOPS = 16
        private const val DEFAULT_MAX_LOOPS = 4

        /** `availableProcessors / 2` loops, between 1 and 4; `-Dsocket.loop.threads=N` overrides it (1..16). */
        fun defaultSize(): Int =
            System.getProperty("socket.loop.threads")?.toIntOrNull()
                ?: (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, DEFAULT_MAX_LOOPS)
    }
}

/** The loop's clock: [System] everywhere but in a test that moves time on while a pass works. */
internal fun interface LoopClock {
    fun nanos(): Long

    object System : LoopClock {
        override fun nanos(): Long = java.lang.System.nanoTime()
    }
}

/** The key scan this runtime has: `Selector.select(Consumer)` where it exists (Android from API 33), else the key set. */
@InternalSocketLoopApi
fun selectedKeysOfThisRuntime(): SelectedKeys =
    if (Selector::class.java.methods.any { it.name == "select" && it.parameterTypes.contentEquals(arrayOf(Consumer::class.java)) }) {
        SelectedKeys.ByConsumer
    } else {
        SelectedKeys.BySet
    }
