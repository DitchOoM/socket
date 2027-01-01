package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

/**
 * The driver that blocks in the loop's [Poller] between passes. The [port]'s sleep word decides whether it may block:
 * news handed over before the sleep is visible skips it, and news after wakes the poller, so none is slept through.
 * Allocates nothing per pass, and each one is a [turn of its thread][withinTurn].
 */
@LoopOnly
@InternalIoApi
class PollingDriver(
    private val poller: Poller,
    private val port: LoopPort<*, *>,
    private val time: LoopTime,
    private val ready: ReadyTokens,
) : PassDriver {
    /** When the loop next runs without input, as its last pass said, and when that pass ended. */
    private var next = NextDue.None
    private var ended = Nanos(0L)

    override fun drive(loop: LoopPass) {
        try {
            // A reading after the pass times the wait; one after the wait is the next pass's time.
            var after = turn(loop) { time.now().also(port::started).also(loop::started) }
            while (after == AfterPass.Wait) after = turn(loop) { sleep(loop, next, ended) }
        } catch (failure: Throwable) {
            port.threw()
            loop.failed(failure)
        }
    }

    /** The wait first, so that nothing the pass left to the thread is kept while the loop sleeps. */
    private inline fun turn(
        loop: LoopPass,
        begin: () -> Nanos,
    ): AfterPass =
        withinTurn {
            val began = begin()
            next = loop.pass(began)
            ended = time.now()
            loop.passed(began, ended)
        }

    /** Waits from [now] for [next], input or news unless news is already in; the reading after it, the next pass's time. */
    internal fun sleep(
        loop: LoopPass,
        next: NextDue,
        now: Nanos,
    ): Nanos =
        when (port.beginSleep(next)) {
            SleepPlan.Await -> {
                loop.sleeping()
                val cause = poller.await(next, ready, now)
                port.endSleep()
                woke(loop, Slept.Waited.of(cause), cause, now)
            }
            SleepPlan.Skip -> {
                // Awake again before the look: news handed over during it wakes nothing, since the next pass runs anyway.
                port.endSleep()
                // Never straight to the next pass: a loop that always has work would not read its sockets.
                val cause = poller.await(NextDue.at(now.value), ready, now)
                woke(loop, Slept.Looked.of(cause), cause, now)
            }
        }

    private fun woke(
        loop: LoopPass,
        sleep: Slept,
        cause: WakeCause,
        from: Nanos,
    ): Nanos {
        val woke = time.now()
        port.waited(ready, cause, woke)
        loop.slept(sleep, from, woke)
        return woke
    }

    /** Makes a [PollingDriver]: the default for a loop that blocks in its poller. */
    companion object : PassDrivers {
        override fun driver(
            poller: Poller,
            port: LoopPort<*, *>,
            time: LoopTime,
            ready: ReadyTokens,
        ): PassDriver = PollingDriver(poller, port, time, ready)
    }
}
