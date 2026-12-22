@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramSlots
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Watch
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * A few threads that any number of datagram machines run on: a server's thousand sessions hold [threads] threads and not a thousand. Each
 * machine lives on one of them, the one with the fewest when it came, and is called from no other thread. A thread is started when the
 * first machine is put on it and ends with [close].
 *
 * The machines' links are [engine]'s: open them with it, on a thread that may wait, and add them to the host from a [LoopCommand]. An open can
 * take seconds (Network.framework's waits for the connection), and every machine of the loop would wait with it. A thread's machines share the
 * memory datagrams are received into and written from ([slots], out of [factory]), so one that waits holds none.
 *
 * A machine is for a limited number of peers. A host keeps the keys of 64, and with more than that at once a datagram of a peer it does not
 * hold makes one, of 40 bytes. A server with any number of peers reads the address bits of its link itself ([com.ditchoom.io.datagram.DatagramInbox]).
 *
 * ```
 * val loops = DatagramLoops(engine, clock = config.clocks.monotonic)
 * val session = loops.host(machine)
 * when (val opened = loops.engine.open(spec)) {
 *     is Opened.Link ->
 *         session.post(
 *             object : LoopCommand {
 *                 override fun run(host: DatagramHost, now: Nanos) {
 *                     if (host.add(opened.local, opened.link) != LinkAdded.Added) opened.link.close()
 *                 }
 *
 *                 // The machine ended first: the link is still the caller's.
 *                 override fun gone(how: LoopEnd) {
 *                     opened.link.close()
 *                 }
 *             },
 *         )
 *     is Opened.Refused -> session.post { _, _ -> machine.noSocket(opened.refusal) }
 * }
 * ```
 */
@InternalDatagramLoopApi
class DatagramLoops(
    val engine: DatagramEngine,
    private val clock: Clock,
    private val factory: BufferFactory,
    threads: Int = 1,
    private val slots: DatagramSlots = DatagramSlots(),
    private val name: String = "datagram-loop",
) {
    private val places = AtomicArray<Place>(threads.coerceAtLeast(1)) { Place.Empty }
    private val state = AtomicReference<State>(State.Open)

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

    /** How many threads run. */
    val running: Int get() = (0 until places.size).count { places.loadAt(it) is Place.Running }

    /**
     * Puts [machine] on a loop, where it is flushed once at the start; a command posted at once may run before that. [ended] is told once when it is
     * over: at once, with [LoopEnd.Closed], when these loops are closed.
     */
    fun host(
        machine: DatagramMachine,
        watch: Watch = Watch.Off,
        ended: LoopEnded = LoopEnded.Untold,
    ): DatagramLoop {
        val place = place()
        place.machines.incrementAndFetch()
        return place.loop.host(machine, factory, watch) { how ->
            place.machines.decrementAndFetch()
            ended.ended(how)
        }
    }

    /** Ends every machine and every thread. Safe to call twice; it does not wait. */
    fun close() {
        state.store(State.Closed)
        for (i in 0 until places.size) {
            when (val place = places.loadAt(i)) {
                is Place.Running -> place.loop.close()
                Place.Empty -> Unit
            }
        }
    }

    private fun place(): Place.Running {
        while (true) {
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
                    val made = Place.Running(LinkLoop("$name-$at", waitingFor(engine), clock, factory, slots))
                    if (places.compareAndSetAt(at, found, made)) {
                        startLoopThread("$name-$at", made.loop::run)
                        // Closed meanwhile: the thread ends as every other does, and tells the machine that is put on it.
                        if (state.load() == State.Closed) made.loop.close()
                        return made
                    }
                    made.loop.discard()
                }
            }
        }
    }

    private fun machinesOn(place: Place): Int =
        when (place) {
            Place.Empty -> 0
            is Place.Running -> place.machines.load()
        }
}
