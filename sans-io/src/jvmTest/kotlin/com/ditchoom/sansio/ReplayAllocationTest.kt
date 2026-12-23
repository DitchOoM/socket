@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.testshared.AllocationWindows
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Replay off costs nothing: a session that is told by its transport not to record reads and writes with 0 B allocated per
 * input (the smallest of the measured windows), as before. Replay on is reported, not gated: bytes and nanoseconds per
 * input, with the JVM and the machine named.
 */
class ReplayAllocationTest {
    private val clock =
        object : Clock {
            override fun now(): Nanos = Nanos(0)

            override suspend fun sleepUntil(time: Nanos) = Unit
        }

    /** Reads what it is offered and writes eight bytes every turn. */
    private class Plain : Machine {
        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            input.bytes.position(input.bytes.limit())
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            out.buffer().writeLong(now.raw)
            out.cut(Mark.EndOfMessage)
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    private class Offered(
        size: Int,
    ) : Inlet {
        val buffer: PlatformBuffer = BufferFactory.managed().allocate(size.bytes).also { it.position(it.limit()) }

        override val bytes: ReadBuffer get() = buffer

        override fun keep(length: Int): ByteSegments = throw UnsupportedOperationException()

        override fun keep(
            length: Int,
            credit: Credit,
        ): ByteSegments = throw UnsupportedOperationException()

        fun again() {
            buffer.position(0)
        }
    }

    private class Room : Outlet {
        val buffer: PlatformBuffer = BufferFactory.managed().allocate(1024.bytes)

        override fun buffer(): WriteBuffer = buffer

        override fun cut(mark: Mark) = Unit

        override fun link(
            body: ByteSegments,
            mark: Mark,
        ): Put = Put.Full

        fun again() {
            buffer.resetForWrite()
        }
    }

    /** A transport that parks: the session runs on it, and the test calls the session's [Driven] as a pump does. */
    private class Parked(
        override val clock: Clock,
        private val replaying: Replaying,
    ) : Transport {
        override val memory: BufferFactory = BufferFactory.managed()
        lateinit var driven: Driven

        override suspend fun run(session: Driven): Failure =
            suspendCoroutine {
                driven = session
            }

        override fun replay(): Replaying = replaying
    }

    private class Rig(
        replaying: Replaying,
        clock: Clock,
    ) {
        val transport = Parked(clock, replaying)
        val session =
            Session(
                object : MachineFactory {
                    override fun machine(
                        session: Session,
                        link: LinkAttempt,
                    ): Machine = Plain()

                    override fun verdict(end: Failure): Failure = end
                },
                Limits.Default,
                Reconnect.Never,
            )
        val offered = Offered(OFFER_BYTES)
        val room = Room()
        var now = 0L

        init {
            suspend { session.runOn(transport) }.startCoroutine(Continuation(EmptyCoroutineContext) { })
            transport.driven.opened(LinkInfo.ByteStream, LaneWake { }, Nanos(0))
        }

        /** One offer of 64 new bytes and one turn that writes eight. */
        fun round() {
            offered.again()
            room.again()
            val _ = transport.driven.onBytes(offered, Mark.None, Nanos(now))
            val _ = transport.driven.onFlush(room, Nanos(now++))
        }

        fun close() {
            transport.driven.onEnd(End.PeerFinished, Nanos(now))
        }
    }

    @Test
    fun replayOffAllocatesNothingPerReadOrWrite() {
        val rig = Rig(Replaying.Off, clock)
        repeat(WARM_UP) { rig.round() }
        val bytes = AllocationWindows.smallestOf { repeat(ROUNDS) { rig.round() } }
        assertEquals(0L, bytes, "bytes allocated by $ROUNDS offers and turns with replay off")
    }

    @Test
    fun theCostOfReplayOnIsReported() {
        val vm = "${System.getProperty("java.vm.name")} ${System.getProperty("java.version")}"
        val machine = "${System.getProperty("os.name")} ${System.getProperty("os.arch")}"
        // off, for the same loop: the ns the recording adds are the difference
        val off = Rig(Replaying.Off, clock)
        repeat(WARM_UP) { off.round() }
        val offNs = nanosPerRound(off)
        // on: each window a recorder of its own, made before the window is timed, so only recording is measured
        val warm = Recorder(64.MiB, WhenFull.Stop)
        val warmRig = Rig(Replaying.of(warm, clock, BufferFactory.managed()), clock)
        repeat(WARM_UP) { warmRig.round() }
        warm.release()
        val times = LongArray(AllocationWindows.WINDOWS)
        var facts = 0
        var recorder = Recorder(64.MiB, WhenFull.Stop)
        var rig = Rig(Replaying.of(recorder, clock, BufferFactory.managed()), clock)
        var w = 0
        val measured =
            AllocationWindows.roundsOn(
                longArrayOf(Thread.currentThread().id),
                AllocationWindows.WINDOWS,
                beforeEach = {
                    recorder = Recorder(64.MiB, WhenFull.Stop)
                    rig = Rig(Replaying.of(recorder, clock, BufferFactory.managed()), clock)
                },
                afterEach = {
                    facts = recorder.recording().all.size
                    assertTrue(recorder.recording().handed === Handed.Whole, "the window fits the budget")
                    recorder.release()
                    w++
                },
            ) {
                val start = System.nanoTime()
                repeat(ROUNDS) { rig.round() }
                times[w] = System.nanoTime() - start
            }
        val windows = measured.all(0).sorted()
        times.sort()
        // an input is an offer or a turn: two per round
        val inputs = 2L * ROUNDS
        println(
            "REPLAY-COST off ${offNs / 2} ns/input; on ${windows[0] / inputs} B/input (median ${windows[windows.size / 2] / inputs}), " +
                "${times[0] / inputs} ns/input fastest (median ${times[times.size / 2] / inputs}), " +
                "${facts.toDouble() / ROUNDS / 2} facts/input, " +
                "$OFFER_BYTES B copied per offer, over ${AllocationWindows.WINDOWS} windows of $ROUNDS rounds ($vm, $machine)",
        )
    }

    private fun nanosPerRound(rig: Rig): Long {
        val windows = LongArray(AllocationWindows.WINDOWS)
        for (w in windows.indices) {
            val start = System.nanoTime()
            repeat(ROUNDS) { rig.round() }
            windows[w] = (System.nanoTime() - start) / ROUNDS
        }
        windows.sort()
        return windows[0]
    }

    private companion object {
        const val OFFER_BYTES = 64
        const val WARM_UP = 40_000
        const val ROUNDS = 5_000
    }
}
