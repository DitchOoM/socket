@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.HostOptions
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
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
) : DatagramLoops {
    private val places = AtomicArray<Place>(options.threads) { Place.Empty }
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

    override val running: Int get() = (0 until places.size).count { places.loadAt(it) is Place.Running }

    override fun host(
        machine: DatagramMachine,
        options: HostOptions,
        ended: LoopEnded,
    ): DatagramLoop {
        val place = place()
        place.machines.incrementAndFetch()
        return place.loop.host(machine, factory, options) { how ->
            place.machines.decrementAndFetch()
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
                    val made =
                        Place.Running(
                            LinkLoop("${options.name}-$at", makeWaiting, clock, factory, options.slots) { places.storeAt(at, Place.Empty) },
                        )
                    if (places.compareAndSetAt(at, found, made)) {
                        startLoopThread("${options.name}-$at", made.loop::run)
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

/** What a platform with an engine answers: [engine], and loops over its links with [factory]'s memory. */
internal fun readyWith(
    engine: DatagramEngine,
    factory: BufferFactory,
): EngineFound = EngineOfAHost(engine) { clock, options -> SharedLinkLoops(engine, clock, factory, options) }
