@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.testkit.flight

import com.ditchoom.trace.LiveFlights
import com.ditchoom.trace.LiveListing
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** How long a recorded body may run before its evidence is written while it still runs. */
internal sealed interface StallBound {
    class After(
        val bound: Duration,
    ) : StallBound

    /** No watch, for [reason]. */
    class Off(
        val reason: String,
    ) : StallBound
}

/**
 * The bound a body runs under: `core.flight.stall` seconds (default [DEFAULT_STALL]) when `core.coroutines.dump` is
 * `on`, else off, so the allocation and timing gates run without the watch.
 */
internal fun stallBoundOf(
    dump: String,
    stall: String,
): StallBound =
    when {
        dump != "on" -> StallBound.Off("core.coroutines.dump is not on for this run")
        stall.isEmpty() -> StallBound.After(DEFAULT_STALL)
        else ->
            when (val seconds = stall.toDoubleOrNull()) {
                null -> StallBound.Off("core.flight.stall is not a number of seconds: $stall")
                else -> StallBound.After(seconds.seconds)
            }
    }

/**
 * Below every outer kill: the Android lane's 300 s without a test event, and the CI steps' timeouts (12 min and more).
 * Above the longest healthy test, which echoes for 120 s.
 */
internal val DEFAULT_STALL: Duration = 180.seconds

/** This run's bound, as the platform reads its settings. */
internal expect fun stallBound(): StallBound

/** A thread of the watch's own, never the body's: [StallTimer.wake] makes it check the watch now. */
internal interface StallTimer {
    fun wake()
}

/** Starts the watch's timer, which calls [StallWatcher.check] and waits as long as it says, or says why it cannot. */
internal expect fun startStallTimer(): TimerStart

internal sealed interface TimerStart {
    class Started(
        val timer: StallTimer,
    ) : TimerStart

    class Unstarted(
        val reason: String,
    ) : TimerStart
}

/** The outermost recorded body being watched, if any. */
internal sealed interface Watch {
    data object Idle : Watch

    class Armed(
        val capture: BodyCapture,
        val bound: Duration,
        val begun: TimeMark,
        val listing: LiveListing,
    ) : Watch
}

/** How a watch was set up for a body: armed, or not for a reason. */
internal sealed interface Armed {
    class Watching(
        val watch: Watch.Armed,
    ) : Armed

    data object NotWatched : Armed
}

/**
 * A recorded test's watch and running body, held from before its runner starts until the runner returns: the body arms
 * them, and the runner still waiting for the body's children keeps them, since a hang there leaves the body returned and
 * the test running, and a child may still call [captureNow].
 */
internal class WatchHold {
    private val armed = AtomicReference<Armed>(Armed.NotWatched)
    private val body = AtomicReference<Recorded>(Recorded.Idle)

    fun hold(
        watch: Armed,
        running: Recorded.Running,
    ) {
        armed.store(watch)
        body.store(running)
    }

    /** The runner returned: the watch ends, unless it already fired, and the body is no longer the one running. */
    fun end() {
        StallWatch.disarm(armed.exchange(Armed.NotWatched))
        TestFlights.left(body.exchange(Recorded.Idle))
    }
}

/**
 * The stall watch of recorded bodies. The outermost body arms it; a timer thread of its own checks it, and once the body
 * has run past its bound writes its evidence while it still runs, once, without touching the body or its dispatcher.
 * The runner's return disarms it ([WatchHold]). Lock-free: one slot, swapped by compare-and-set.
 */
internal class StallWatcher(
    /** What a body's running time is measured on. */
    private val time: TimeSource,
    /** Starts the thread that calls [check], on the first body. */
    private val startTimer: () -> TimerStart,
) {
    private val slot = AtomicReference<Watch>(Watch.Idle)
    private val timerState = AtomicReference<TimerStart>(TimerStart.Unstarted("not started yet"))
    private val starting = AtomicInt(0)

    /** Arms the watch for the outermost body about to run, when this run has a bound and a timer. */
    fun arm(capture: BodyCapture): Armed {
        val bound =
            when (val b = stallBound()) {
                is StallBound.Off -> return Armed.NotWatched
                is StallBound.After -> heavyBound(capture, b.bound)
            }
        val timer =
            when (val t = timer()) {
                is TimerStart.Unstarted -> return Armed.NotWatched
                is TimerStart.Started -> t.timer
            }
        val watch = Watch.Armed(capture, bound, time.markNow(), LiveFlights.start())
        slot.store(watch)
        timer.wake()
        return Armed.Watching(watch)
    }

    /** A test under the heavy capture writes its evidence while still running after [HEAVY_STALL], not [bound]. */
    private fun heavyBound(
        capture: BodyCapture,
        bound: Duration,
    ): Duration {
        if (captureHeavyIds().isEmpty()) return bound
        val name =
            when (val read = testNameOf(capture.site)) {
                is SiteName.Found -> read.name
                is SiteName.Unread -> return bound
            }
        return when (captureOf(name)) {
            is Capture.Normal -> bound
            is Capture.Heavy -> minOf(bound, HEAVY_STALL)
        }
    }

    /** The body left: its watch ends, unless it already fired. */
    fun disarm(armed: Armed) {
        when (armed) {
            is Armed.NotWatched -> Unit
            is Armed.Watching -> if (slot.compareAndSet(armed.watch, Watch.Idle)) armed.watch.listing.end()
        }
    }

    /**
     * The timer's thread: writes the evidence of a body past its bound, once, and returns how long to wait before the
     * next check.
     */
    fun check(): Duration =
        when (val seen = slot.load()) {
            is Watch.Idle -> IDLE_WAIT
            is Watch.Armed -> {
                val ran = seen.begun.elapsedNow()
                if (ran < seen.bound) {
                    seen.bound - ran
                } else {
                    // Fired: the body keeps running, unwatched, and its exit finds the slot no longer its own.
                    if (slot.compareAndSet(seen, Watch.Idle)) {
                        // The listing ends before a line is written: whoever reads the evidence finds nothing still listed.
                        TestFlights.stalled(seen.capture, ran, seen.listing.end())
                    }
                    IDLE_WAIT
                }
            }
        }

    private fun timer(): TimerStart {
        if (starting.compareAndSet(0, 1)) timerState.store(startTimer())
        return timerState.load()
    }

    private companion object {
        /** How long the timer sleeps with nothing armed; [arm] wakes it sooner. */
        val IDLE_WAIT: Duration = 60.seconds
    }
}

/** The process's watch: a body that hangs hangs on the machine's time, whatever clock its test runs on. */
internal val StallWatch = StallWatcher(TimeSource.Monotonic, ::startStallTimer)
