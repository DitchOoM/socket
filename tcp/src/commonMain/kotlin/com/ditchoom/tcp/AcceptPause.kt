@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.Clocks
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How long a listener waits before it accepts again after the system refused an accept for want of something that comes back (a
 * descriptor, memory, buffers): [INITIAL], doubled at each refusal in a row up to [LONGEST], and back to [INITIAL] once an accept
 * succeeded. The wait is on the connection configuration's own clock, so a simulation drives it. A listener that spun on the refusal
 * would take the CPU the system needs to free what it is short of, and one that ended its flow would turn a passing shortage into
 * a dead server.
 */
internal class AcceptPause(
    private val clocks: Clocks,
) {
    private var next = INITIAL

    /** The pause the next refusal waits: for a test and the observer's fact. */
    val upcoming: Duration get() = next

    /** An accept was refused for a shortage: waits [upcoming], then doubles it. */
    suspend fun shortage() {
        val wait = next
        next = minOf(next * 2, LONGEST)
        val clock = clocks.monotonic
        clock.sleepUntil(Nanos(clock.now().raw + wait.inWholeNanoseconds))
    }

    /** An accept succeeded: the next shortage starts from the shortest pause again. */
    fun recovered() {
        next = INITIAL
    }

    companion object {
        val INITIAL: Duration = 10.milliseconds
        val LONGEST: Duration = 1.seconds
    }
}
