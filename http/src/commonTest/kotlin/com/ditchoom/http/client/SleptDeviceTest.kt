@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A device that sleeps with a connection in the pool: the clock the client waits on stood still, the server's did not. A connection older
 * than the pool keeps one is not lent, whatever clock says so, and a calendar that is set never makes one look younger.
 */
class SleptDeviceTest {
    private fun TestScope.call(
        rig: ClientRig,
        url: String,
    ): Deferred<HttpResult<String>> = async { rig.http.get(url, Bodies.Text) }.also { runCurrent() }

    private suspend fun TestScope.answered11(rig: ClientRig): MachineHarness {
        val call = call(rig, "$PLAIN/x")
        val link = rig.link(PLAIN)
        runCurrent()
        link.feed("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
        runCurrent()
        call.await().success()
        return link
    }

    @Test
    fun anHttp11ConnectionIdleThroughALongSleepIsNotLent() =
        runTest {
            val rig = ClientRig()
            answered11(rig)
            pass(rig, 1.seconds)
            rig.wall.moves(1.hours)
            answered11(rig)
            assertEquals(2, rig.net(PLAIN).dials, "the server gave the first one up long ago")
            rig.cut()
        }

    @Test
    fun anHttp2ConnectionIdleThroughALongSleepIsNotLent() =
        runTest {
            val rig = ClientRig()
            repeat(2) {
                val call = call(rig, "https://a.test/x")
                val peer = peer(rig, A)
                peer.head(1, end = true)
                runCurrent()
                call.await().success()
                pass(rig, 1.seconds)
                rig.wall.moves(1.hours)
            }
            assertEquals(2, rig.net(A).dials)
            rig.cut()
        }

    /** With no lifetime limit only the idle limit can say it. */
    @Test
    fun theIdleLimitAloneKeepsAnHttp2ConnectionThatSleptFromBeingLent() =
        runTest {
            val rig = ClientRig(settings = { it.withPool(PoolLimits.Default.withLifetime(Lifetime.Unbounded)) })
            repeat(2) {
                val call = call(rig, "https://a.test/x")
                val peer = peer(rig, A)
                peer.head(1, end = true)
                runCurrent()
                call.await().success()
                pass(rig, 1.seconds)
                rig.wall.moves(1.hours)
            }
            assertEquals(2, rig.net(A).dials)
            rig.cut()
        }

    @Test
    fun aShortSleepAndACalendarSetBackKeepTheConnection() {
        for (moved in listOf(30.seconds, (-1).hours, (-20_000).days)) {
            runTest {
                val rig = ClientRig()
                val link = answered11(rig)
                pass(rig, 1.seconds)
                rig.wall.moves(moved)
                val call = call(rig, "$PLAIN/x")
                link.feed("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
                runCurrent()
                call.await().success()
                assertEquals(1, rig.net(PLAIN).dials, "$moved")
                rig.cut()
            }
        }
    }

    @Test
    fun aConnectionInUseIsNotEndedByTheCalendar() =
        runTest {
            val rig = ClientRig()
            val call = call(rig, "https://a.test/x")
            val peer = peer(rig, A)
            peer.head(1)
            rig.wall.moves(10.days)
            pass(rig, 1.seconds)
            peer.data(1, "still here", end = true)
            runCurrent()
            assertEquals("still here", call.await().success())
            rig.cut()
        }

    private class Ages {
        val clock = VirtualClock()
        val wall = Wall(clock)
        val ages = AgeClock(clock, Calendar.Is(wall))
        private val from: Nanos = ages.now()

        fun wait(time: Duration) = clock.advance(time.inWholeNanoseconds)

        fun age(): Duration = (ages.now().raw - from.raw).nanoseconds
    }

    @Test
    fun theAgeIsTheClockAndTheSleeps() {
        val a = Ages()
        a.wait(2.seconds)
        assertEquals(2.seconds, a.age())
        a.wall.moves(1.hours)
        a.wait(1.seconds)
        assertEquals(1.hours + 3.seconds, a.age())
        a.wall.moves((-2).hours)
        a.wait(1.seconds)
        assertEquals(1.hours + 4.seconds, a.age(), "set back: nothing is taken away")
        a.wall.moves(10.minutes)
        a.wait(1.seconds)
        assertEquals(1.hours + 10.minutes + 5.seconds, a.age(), "and the next sleep counts from there")
        a.wall.moves(20_000.days)
        a.wait(1.seconds)
        assertTrue(a.age() < 31.days, "a calendar set for the first time is no sleep of a lifetime: ${a.age()}")
    }

    @Test
    fun aCalendarThatJittersByLessThanASecondCountsNothing() {
        val a = Ages()
        repeat(10_000) {
            a.wall.moves(if (it % 2 == 0) 900.milliseconds else (-900).milliseconds)
            a.wait(10.milliseconds)
            a.age().let { }
        }
        assertEquals(100.seconds, a.age())
    }
}
