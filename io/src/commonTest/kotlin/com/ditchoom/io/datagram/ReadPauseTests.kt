@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.sansio.Nanos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The pauses after failed reads, on times the test names. */
class ReadPauseTests {
    private val growing = listOf(10, 20, 40, 80, 160, 320, 640, 1000, 1000).map { it.milliseconds }

    private fun at(time: Duration) = Nanos(time.inWholeNanoseconds)

    /** A machine that is slow lets the reader go long after the pause was over. The read it then makes fails at once: that is no quiet time. */
    @Test
    fun aReaderThatIsLetGoLateBacksOffAllTheSame() {
        val pause = ReadPause()
        var now = 0.seconds
        val pauses =
            growing.map {
                val rests = pause.failed(at(now))
                now += rests + 5.seconds
                pause.readsAgain(at(now))
                rests
            }
        assertEquals(growing, pauses)
    }

    @Test
    fun aReadThatWaitedLongBeforeItFailedStartsThePausesAgain() {
        val pause = ReadPause()
        var now = 0.seconds
        repeat(5) {
            now += pause.failed(at(now))
            pause.readsAgain(at(now))
        }
        now += 1.hours
        assertEquals(ReadPause.SHORTEST, pause.failed(at(now)))
        assertEquals(1, pause.failures)
    }

    @Test
    fun aDatagramStartsThePausesAgain() {
        val pause = ReadPause()
        pause.failed(at(0.seconds))
        pause.failed(at(10.milliseconds))
        pause.took()
        assertEquals(ReadPause.SHORTEST, pause.failed(at(20.milliseconds)))
    }

    /** One word for each time the reads go on failing until the pause is the longest, and none for a failure that passes. */
    @Test
    fun aFailureThatLastsIsToldOnce() {
        val pause = ReadPause()
        var now = 0.seconds
        val told =
            (1..20).count {
                now += pause.failed(at(now))
                pause.readsAgain(at(now))
                pause.lasts == ReadPause.Lasts.SinceNow
            }
        assertEquals(1, told)
        pause.took()
        pause.failed(at(now))
        assertEquals(ReadPause.Lasts.NotYet, pause.lasts)
    }
}
