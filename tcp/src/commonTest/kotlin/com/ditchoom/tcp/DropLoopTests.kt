@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.Clocks
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The drain of a graceful close over scripted receives and a held clock: what is there already always goes, whatever is left of the limit. */
class DropLoopTests {
    private val clock = HandClock()
    private val marks = Clocks(clock, Clocks.System.wall).marks

    /** A receive queue of [queued] bytes, taken [chunk] at a time, and a peer that sends [later] more, one receive each, a second apart. */
    private inner class Socket(
        val queued: Int,
        private val chunk: Int = 16,
        private var later: Int = 0,
        private val refills: Int = 0,
    ) {
        var left = queued
        var waits = ArrayList<Duration>()

        fun now(): Dropped {
            if (left == 0) return Dropped.Nothing
            val n = minOf(chunk, left)
            left -= n
            left += refills
            return Dropped.Bytes(n)
        }

        fun wait(remaining: Duration): Dropped {
            waits += remaining
            if (later == 0) return Dropped.Over
            later--
            clock.advance(1.seconds)
            return Dropped.Bytes(1)
        }
    }

    private suspend fun drain(
        limit: Duration,
        socket: Socket,
    ) {
        val until = marks.markNow() + limit
        dropWhatComes({ socket.queued }, socket::now, until::hasPassedNow) { socket.wait(-until.elapsedNow()) }
    }

    @Test
    fun aDrainWithNothingLeftOfItsLimitStillDropsWhatIsThere() =
        runTest {
            val socket = Socket(queued = 100)
            drain(Duration.ZERO, socket)
            assertEquals(0, socket.left, "unread bytes left behind turn the close into a reset")
            assertEquals(emptyList(), socket.waits, "no wait without time for one")
        }

    @Test
    fun aPeerThatGoesOnSendingDoesNotHoldADrainWithNoTimeLeft() =
        runTest {
            val socket = Socket(queued = 100, refills = 16)
            drain(Duration.ZERO, socket)
            assertEquals(emptyList(), socket.waits)
        }

    @Test
    fun afterWhatIsThereEachWaitGetsWhatIsLeftOfTheOneLimit() =
        runTest {
            val socket = Socket(queued = 20, later = 10)
            drain(3.seconds, socket)
            assertEquals(listOf(3.seconds, 2.seconds, 1.seconds), socket.waits)
        }

    @Test
    fun thePeersEndEndsTheDrainAtEitherStep() =
        runTest {
            val socket = Socket(queued = 0)
            drain(3.seconds, socket)
            assertEquals(1, socket.waits.size)
            var waited = 0
            dropWhatComes({ 5 }, { Dropped.Over }, { false }) {
                waited++
                Dropped.Nothing
            }
            assertEquals(0, waited)
        }
}
