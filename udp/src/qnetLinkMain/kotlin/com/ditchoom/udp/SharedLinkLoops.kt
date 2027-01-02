@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.HostOptions
import com.ditchoom.io.loop.reportOnThisThread
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.datagram.LinkUnfinished
import com.ditchoom.transport.datagram.awaitOrUntil
import com.ditchoom.transport.datagram.close
import com.ditchoom.transport.datagram.limitOf
import com.ditchoom.transport.datagram.told
import com.ditchoom.transport.shutdownReportOf
import kotlinx.coroutines.Job
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/** [DatagramLoops] over an engine whose links a poller waits on. */
internal class SharedLinkLoops(
    override val engine: DatagramEngine,
    private val clock: Clock,
    private val factory: BufferFactory,
    private val options: LoopsOptions = LoopsOptions.Default,
    /** What a loop waits with; called on that loop's thread. */
    private val makeWaiting: () -> LoopWaiting = { waitingFor(engine) },
    /** Runs a loop's body on a thread of its own with this name; throws when the system has none. */
    private val startThread: (String, () -> Unit) -> Unit = ::startLoopThread,
    /**
     * Where a loop's engine is settled before its thread exists: the first look at the host unpacks and loads a native library, which waits
     * for the disk and for random, so no loop's thread (nor the caller's) may be the one that does it. Runs the step it is given, on a worker.
     */
    private val settlesOn: (() -> Unit) -> Unit = { step -> startLoopThread("${options.name}-load") { settleOnAWorker(step) } },
) : DatagramLoops {
    private val places = AtomicArray<Place>(options.threads) { Place.Empty }
    private val state = AtomicReference<State>(State.Open)

    /** Parent of what each loop completes when it has stopped, so of loops that failed as well. Over when these are closed and all have. */
    private val stopped = Job()

    /** How many machines were ever hosted here: what their links sent is not seen by these loops, so a close after one says HandedOver. */
    private val hosted = AtomicInt(0)

    /** What a loop could not give back, for whoever asks what a close left. */
    private val kept = AtomicReference<List<End.Threw>>(emptyList())

    private enum class State { Open, Closed }

    /** One thread's place: made when a machine is first put there. */
    private sealed interface Place {
        data object Empty : Place

        class Running(
            val loop: LinkLoop,
        ) : Place {
            val machines = AtomicInt(0)
        }
    }

    override val running: Int get() = (0 until places.size).count { places.loadAt(it) is Place.Running }

    override fun host(
        machine: DatagramMachine,
        options: HostOptions,
        ended: LoopEnded,
    ): DatagramLoop {
        // Until this is over [stopped] is not either: whoever closes these loops waits for the memory a machine takes that comes meanwhile.
        val coming = Job(stopped)
        try {
            if (coming.isActive) return hostOn(place(), machine, options, ended)
        } finally {
            coming.complete()
        }
        return neverHosted(ended)
    }

    private fun neverHosted(ended: LoopEnded) = NeverHosted.also { it.tell { ended.ended(LoopEnd.Closed) } }

    private fun hostOn(
        place: Place,
        machine: DatagramMachine,
        options: HostOptions,
        ended: LoopEnded,
    ): DatagramLoop {
        if (place !is Place.Running) return neverHosted(ended)
        place.machines.incrementAndFetch().let { }
        hosted.incrementAndFetch().let { }
        return place.loop.host(machine, factory, options) { how ->
            place.machines.decrementAndFetch().let { }
            ended.ended(how)
        }
    }

    override fun close() {
        state.store(State.Closed)
        for (i in 0 until places.size) {
            when (val place = places.loadAt(i)) {
                is Place.Running -> place.loop.close()
                Place.Empty -> Unit
            }
        }
        stopped.complete()
    }

    override suspend fun close(how: Shutdown): ShutdownReport {
        close()
        if (!stopped.isCompleted) clock.awaitOrUntil(clock.limitOf(how)) { stopped.join() }
        val left = ArrayList<UnfinishedWhy>()
        if (!stopped.isCompleted) left.add(UnfinishedWhy.LimitReached)
        kept.load().mapTo(left) { UnfinishedWhy.CloseFailed(it) }
        // May it say Confirmed? Only when no machine was ever hosted: what a machine's link sent is not seen from here (HandedOver).
        return shutdownReportOf(left.map { LinkUnfinished(Where.Link(options.name), it, 0, emptyList()) }, hosted.load())
    }

    private fun keep(thrown: Throwable) {
        while (true) {
            val before = kept.load()
            if (kept.compareAndSet(before, before + End.Threw(thrown))) return
        }
    }

    /** Where the next machine goes, or [Place.Empty] when these loops are closed. */
    private fun place(): Place {
        while (state.load() == State.Open) {
            var emptiest: Place = places.loadAt(0)
            var at = 0
            for (i in 1 until places.size) {
                val candidate = places.loadAt(i)
                if (machinesOn(candidate) < machinesOn(emptiest)) {
                    emptiest = candidate
                    at = i
                }
            }
            when (val found = emptiest) {
                is Place.Running -> return found
                Place.Empty -> {
                    val made =
                        Place.Running(
                            LinkLoop(
                                "${options.name}-$at",
                                makeWaiting,
                                clock,
                                factory,
                                options.slots,
                                onFailed = { places.storeAt(at, Place.Empty) },
                                onKept = ::keep,
                                stopped = Job(stopped),
                            ),
                        )
                    if (places.compareAndSetAt(at, found, made)) {
                        settlesOn { settleThenStart("${options.name}-$at", at, made) }
                        // Closed meanwhile: the thread ends as every other does, and tells the machine that is put on it.
                        if (state.load() == State.Closed) made.loop.close()
                        return made
                    }
                    made.loop.discard(LoopEnd.Closed)
                }
            }
        }
        return Place.Empty
    }

    /** The engine says how a loop waits (and loads what it needs to say) here, before the loop's thread is there to ask it. */
    private fun settleThenStart(
        name: String,
        at: Int,
        made: Place.Running,
    ) {
        // A look that threw is asked again by the loop, which ends with it (LoopFailed) as before.
        try {
            engine.linksWaitBy.let { }
        } catch (thrown: Throwable) {
            reportOnThisThread(thrown)
        }
        start(name, at, made)
    }

    /** Without a thread its place is empty again, and the machines that others put on it meanwhile hear why. */
    private fun start(
        name: String,
        at: Int,
        made: Place.Running,
    ) = try {
        startThread(name, made.loop::run)
    } catch (thrown: Throwable) {
        places.compareAndSetAt(at, made, Place.Empty).let { }
        made.loop.discard(LoopEnd.LoopFailed(End.Threw(thrown)))
        throw thrown
    }

    private fun machinesOn(place: Place): Int =
        when (place) {
            Place.Empty -> 0
            is Place.Running -> place.machines.load()
        }
}

/** What [SharedLinkLoops] settles a loop's engine with, on a worker of its own: a step that throws is told to nobody but the thread's report. */
private fun settleOnAWorker(step: () -> Unit) =
    try {
        step()
    } catch (thrown: Throwable) {
        reportOnThisThread(thrown)
    }

/** For a machine that came when the loops were closed: each command is told so, on the thread that posts it. */
private object NeverHosted : DatagramLoop {
    override fun post(command: LoopCommand) = tell { command.gone(LoopEnd.Closed) }

    override fun close() = Unit

    inline fun tell(told: () -> Unit) =
        try {
            told()
        } catch (thrown: Throwable) {
            reportOnThisThread(thrown)
        }
}

/** What a platform with an engine answers: [engine], and loops over its links with [factory]'s memory. */
internal fun readyWith(
    engine: DatagramEngine,
    factory: BufferFactory,
): EngineFound = EngineOfAHost(engine) { clock, options -> SharedLinkLoops(engine, clock, factory, options) }
