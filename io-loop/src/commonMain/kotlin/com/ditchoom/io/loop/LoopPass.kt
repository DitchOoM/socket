package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

/**
 * What runs on a loop: one pass at a time, on the loop's one thread. A [PassDriver] decides when a pass runs and what the
 * thread does between passes; everything here is called by the driver, on that thread, in the order the contract states:
 * [started] once, then [pass] and [passed] for every pass, with [skipped] or [sleeping] and [slept] between two passes,
 * and [failed] once if anything the driver called threw.
 */
@InternalIoApi
interface LoopPass {
    /** The driver's first reading of the loop's time, before the first pass. */
    fun started(now: Nanos) = Unit

    /** One pass begun at [now]: due deadlines, input, handed-over work, output. When the loop next needs to run without input. */
    fun pass(now: Nanos): NextDue

    /** The pass that began at [began] ended at [ended]: the driver waits for the next pass, or the loop ends here. */
    fun passed(
        began: Nanos,
        ended: Nanos,
    ): AfterPass

    /** News arrived before the loop could sleep: whether the driver looks at the sockets, without waiting, before the next pass. */
    fun skipped(): SkippedSleep

    /** The driver is about to block in its poller. */
    fun sleeping() = Unit

    /** The loop stopped waiting at [woke]; it began to at [from], and [sleep] says how it went. */
    fun slept(
        sleep: Slept,
        from: Nanos,
        woke: Nanos,
    ) = Unit

    /** What a pass, or another call of the driver's, threw: the loop ends, and nothing of it is called again. */
    fun failed(failure: Throwable)
}

/** What a loop does once a pass has ended. */
@InternalIoApi
enum class AfterPass {
    /** Waits for input, work or a deadline, then runs the next pass. */
    Wait,

    /** Runs no further pass: the loop has stopped. */
    End,
}

/** What the driver does when news arrived before the loop could sleep. */
@InternalIoApi
enum class SkippedSleep {
    /** Looks at the sockets without waiting, so a loop that always has work still reads them. */
    Look,

    /** Runs the next pass at once. */
    Pass,
}

/** How the time between two passes went. Every value is made once: a pass allocates nothing to report it. */
@InternalIoApi
sealed interface Slept {
    /** The driver blocked in its poller, and [cause] ended the wait. */
    class Waited private constructor(
        val cause: WakeCause,
    ) : Slept {
        companion object {
            private val all = WakeCause.entries.map(::Waited)

            fun of(cause: WakeCause): Waited = all[cause.ordinal]
        }
    }

    /** News arrived before the sleep; the driver looked at the sockets without waiting, and found [cause]. */
    class Looked private constructor(
        val cause: WakeCause,
    ) : Slept {
        companion object {
            private val all = WakeCause.entries.map(::Looked)

            fun of(cause: WakeCause): Looked = all[cause.ordinal]
        }
    }

    /** News arrived before the sleep, and the next pass runs at once. */
    data object Skipped : Slept
}

/** Runs a [LoopPass]'s passes on the calling thread until the loop ends: the body of the loop's thread. */
@InternalIoApi
fun interface PassDriver {
    fun drive(loop: LoopPass)
}

/** The loop's time, read by its driver around passes and waits. */
@InternalIoApi
fun interface LoopTime {
    fun now(): Nanos
}

/** Makes a loop's driver from what the loop owns: its poller, its port, its time and the tokens its passes read. */
@InternalIoApi
fun interface PassDrivers {
    fun driver(
        poller: Poller,
        port: LoopPort<*, *>,
        time: LoopTime,
        ready: ReadyTokens,
    ): PassDriver
}
