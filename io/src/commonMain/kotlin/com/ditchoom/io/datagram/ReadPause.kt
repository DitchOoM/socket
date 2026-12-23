@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.Nanos
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How long a socket is left alone when reading it fails and it does not say that it is closed: [SHORTEST], doubled at each failure with no
 * datagram in between up to [LONGEST]. A failure may be the next read's too, and a poller would report it at once each time. The pauses
 * start again after a datagram, and after a read that waited more than twice the last pause before it failed: the socket worked meanwhile,
 * or had nothing, so an error that comes once an hour is never met with the longest pause. That time is counted from the moment the socket
 * is read again ([readsAgain]) and not from the last failure: a reader that a busy machine lets go late had no quiet time. Whoever reads
 * waits on its own clock; one thread at a time.
 */
@InternalIoApi
class ReadPause {
    /** Failures since the last datagram. */
    var failures: Int = 0
        private set

    /** Whether the last failure is one that lasts. */
    var lasts: Lasts = Lasts.NotYet
        private set
    private var next = SHORTEST
    private var lastPause = SHORTEST
    private var readingSince = 0L

    /** A read failed at [now]: how long to wait before the next one. */
    fun failed(now: Nanos): Duration {
        if (failures > 0 && now.raw - readingSince > (lastPause * 2).inWholeNanoseconds) took()
        failures++
        val pause = next
        lasts =
            when {
                pause < LONGEST -> Lasts.NotYet
                lastPause < LONGEST -> Lasts.SinceNow
                else -> Lasts.StillSo
            }
        lastPause = pause
        next = minOf(pause * 2, LONGEST)
        readingSince = now.raw + pause.inWholeNanoseconds
        return pause
    }

    /** The pause is over and the socket is read again, at [now]. */
    fun readsAgain(now: Nanos) {
        readingSince = now.raw
    }

    /** A datagram came: the next failure waits the shortest time again. */
    fun took() {
        failures = 0
        next = SHORTEST
        lastPause = SHORTEST
    }

    /** Whether reading fails for so long that the pause has grown to [LONGEST]. */
    @InternalIoApi
    enum class Lasts {
        NotYet,

        /** This failure is the first with the longest pause: the one to tell somebody. */
        SinceNow,
        StillSo,
    }

    @InternalIoApi
    companion object {
        val SHORTEST: Duration = 10.milliseconds
        val LONGEST: Duration = 1.seconds
    }
}
