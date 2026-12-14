package com.ditchoom.io.testkit.echo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class LaneGaugeTests {
    @Test
    fun aLaneThatHasHeardNothingSaysSoInsteadOfPrintingAZeroRoundTrip() {
        assertEquals("ok 0 late 0 fail 0 | rtt - | no echo answered yet", LaneGauge().read().line(10.seconds))
    }

    @Test
    fun countsAreByOutcomeAndTheLastRoundTripIsTheLastReply() {
        val gauge = LaneGauge()
        gauge.answered(listOf(EchoOutcome.OnTime(1, 76.milliseconds)), at = 5.seconds)
        gauge.answered(
            listOf(EchoOutcome.Late(2, 15.seconds, 2.seconds), EchoOutcome.OnTime(3, 90.milliseconds)),
            at = 20.seconds,
        )
        gauge.failed()

        val reading = gauge.read()
        assertEquals(2, reading.ok)
        assertEquals(1, reading.late)
        assertEquals(1, reading.failed)
        assertEquals(90.milliseconds, reading.lastRoundTrip)
        assertEquals("ok 2 late 1 fail 1 | rtt 90 ms | answered 3.5 s ago", reading.line(23.seconds + 500.milliseconds))
    }

    @Test
    fun anEmptyReadChangesNothing() {
        val gauge = LaneGauge()
        gauge.answered(emptyList(), at = 1.seconds)
        assertEquals(LaneReading(), gauge.read())
    }

    @Test
    fun theTimeSinceTheLastAnswerReadsAtAGlanceAtEveryScale() {
        assertEquals("0.0 s", ago(0.milliseconds))
        assertEquals("59.9 s", ago(59_900.milliseconds))
        assertEquals("2 min 5 s", ago(2.minutes + 5.seconds))
        assertEquals("1 h 2 min", ago(62.minutes))
        // A clock reading from before the last answer (a tick racing the loop) is never a negative age.
        assertEquals("0.0 s", ago((-3).seconds))
    }
}
