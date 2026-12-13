package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

/**
 * The driver that blocks in the loop's [Poller] between passes. The [port]'s sleep word decides whether it may block:
 * news handed over before the sleep is visible skips it, and news after wakes the poller, so none is slept through.
 * Allocates nothing per pass.
 */
@LoopOnly
@InternalIoApi
class PollingDriver(
    private val poller: Poller,
    private val port: LoopPort<*, *>,
    private val time: LoopTime,
    private val ready: ReadyTokens,
) : PassDriver {
    override fun drive(loop: LoopPass) {
        try {
            // A reading after the pass times the wait; one after the wait is the next pass's time.
            var began = time.now()
            loop.started(began)
            while (true) {
                val next = loop.pass(began)
                val ended = time.now()
                when (loop.passed(began, ended)) {
                    AfterPass.Wait -> began = sleep(loop, next, ended)
                    AfterPass.End -> return
                }
            }
        } catch (failure: Throwable) {
            loop.failed(failure)
        }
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
                woke(loop, Slept.Waited.of(cause), now)
            }
            SleepPlan.Skip -> {
                // Awake again before the look: news handed over during it wakes nothing, since the next pass runs anyway.
                port.endSleep()
                when (loop.skipped()) {
                    SkippedSleep.Look -> woke(loop, Slept.Looked.of(poller.await(NextDue.at(now.value), ready, now)), now)
                    SkippedSleep.Pass -> woke(loop, Slept.Skipped, now)
                }
            }
        }

    private fun woke(
        loop: LoopPass,
        sleep: Slept,
        from: Nanos,
    ): Nanos {
        val woke = time.now()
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
