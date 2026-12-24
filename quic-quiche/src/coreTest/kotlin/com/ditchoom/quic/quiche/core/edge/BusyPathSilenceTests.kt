package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.loop.Span
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.quiche.core.path.PathNews
import com.ditchoom.quic.quiche.core.path.SilenceThreshold
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.read
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A client that never stops writing on a path that eats everything, on a real core pair on virtual time. Each new
 * packet restarts quiche's PTO timer, as RFC 9002 section 6.2.1 has it, so a write every 250 ms on a path of 60 ms keeps
 * the timer from expiring again: the path must be judged by how long the oldest send has gone unanswered. An elevator
 * ride of 2026-12-23 showed it, one expiry in four seconds.
 */
class BusyPathSilenceTests {
    @Test
    fun aPathThatEatsEveryWriteOfABusyClientIsSilentAtTheFloor() =
        standbyRun { run ->
            run.stopEcho()
            val writer = run.writing(this)
            run.pair.runFor(5.seconds)
            assertIs<PathNews.Answering>(run.news(), "the path answers before it goes dark")
            run.pair.defaultDark = true
            run.pair.pinnedDark = true
            val darkAt = run.pair.now()
            run.pair.runUntil(within = 10.seconds) { run.news() is PathNews.Silent }
            val took = run.pair.now() - darkAt
            writer.cancel()
            // The oldest send without an answer left up to one round trip before the dark or one write after it.
            val latest = SilenceThreshold.SHIPPED.floor.nanos + (WRITE_EVERY + SLACK).inWholeNanoseconds
            assertTrue(took <= latest, "declared ${took / NANOS_PER_MILLI} ms after the path went dark, not by ${latest / NANOS_PER_MILLI}")
        }

    /** Wi-Fi eats everything while the platform still names it: the standby link is asked once an answer is late, and carries. */
    @Test
    fun aBusyClientOnADeadPathIsCarriedByTheStandbyLinkOnceAnAnswerIsLate() =
        standbyRun { run ->
            run.stopEcho()
            val writer = run.writing(this)
            run.pair.runFor(5.seconds)
            run.pair.defaultDark = true
            val darkAt = run.pair.now()
            run.pair.runUntil(within = 10.seconds) { run.carried.pin is SocketPin.Network }
            val took = run.pair.now() - darkAt
            writer.cancel()
            // The answer is late, then one round trip of the new path's own challenge.
            val roundTrip = run.pair.oneWay * 2
            val late = SilenceThreshold.SHIPPED.late(Span(roundTrip.inWholeNanoseconds), PEERS_ACK_DELAY)
            val latest = late.nanos + (WRITE_EVERY + roundTrip + SLACK).inWholeNanoseconds
            println("[late] carried by the standby link ${took / NANOS_PER_MILLI} ms after the path went dark")
            assertTrue(took <= latest, "carried ${took / NANOS_PER_MILLI} ms after the path went dark, not by ${latest / NANOS_PER_MILLI}")
        }

    /** A path back before the other network answered keeps the connection: the early move is given up, and nothing migrated. */
    @Test
    fun aPathThatAnswersAgainFirstKeepsTheConnection() =
        standbyRun { run ->
            run.stopEcho()
            val writer = run.writing(this)
            run.pair.runFor(5.seconds)
            run.pair.defaultDark = true
            run.pair.pinnedDark = true
            run.pair.runUntil(within = 2.seconds) { run.pinned == 1 }
            run.pair.defaultDark = false
            run.pair.runUntil(within = 2.seconds) { run.pair.secondsClosed == 1 }
            run.pair.pinnedDark = false
            run.pair.runFor(5.seconds)
            writer.cancel()
            assertIs<SocketPin.Default>(run.carried.pin)
            assertEquals(1, run.pinned, "asked again though the path answers")
            assertEquals(0, run.unpinned, "a fresh port on the same network for an answer that was only late")
        }

    /** The last spare id is kept for a move the monitor or a silence wants: a late answer spends none, the silence does. */
    @Test
    fun aLateAnswerLeavesTheLastSpareIdToTheSilence() =
        standbyRun(STANDBY_OPTIONS.withActiveConnectionIdLimit(ONE_SPARE)) { run ->
            run.stopEcho()
            val writer = run.writing(this)
            run.pair.runFor(5.seconds)
            run.pair.defaultDark = true
            run.pair.runUntil(within = 10.seconds) { run.pinned == 1 || run.news() is PathNews.Silent }
            assertIs<PathNews.Silent>(run.news(), "the last spare id went to an answer that was only late")
            run.pair.runUntil(within = 2.seconds) { run.carried.pin is SocketPin.Network }
            writer.cancel()
            assertIs<SocketPin.Network>(run.carried.pin, "the silence had no id left to move with")
        }

    /** An idle client owes no data: no answer is late, and the standby link is not asked, whatever its reads wait for. */
    @Test
    fun anIdleClientAsksNoOtherNetwork() =
        standbyRun { run ->
            run.stopEcho()
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runFor(1_900.milliseconds)
            run.pair.defaultDark = false
            run.pair.runFor(20.seconds)
            assertEquals(0, run.pinned)
        }

    /** The same writes on a path that only takes 900 ms there and back: slow is not silent. */
    @Test
    fun aBusyClientOnASlowPathThatAnswersIsNeverSilent() =
        standbyRun { run ->
            run.stopEcho()
            run.pair.oneWay = 450.milliseconds
            val writer = run.writing(this)
            // The smoothed round trip follows the change first.
            run.pair.runFor(30.seconds)
            val before = run.silences()
            run.pair.runFor(60.seconds)
            val times = run.silences() - before
            writer.cancel()
            assertEquals(0L, times, "a path that answers after 900 ms was called late or silent $times times")
        }

    private fun StandbyRun.news(): PathNews =
        pair.client.parts.news
            .read()

    private fun StandbyRun.silences(): Long {
        val news = pair.client.parts.news
        return news.told().silences
    }

    /** One stream written every [WRITE_EVERY] whatever comes back, its echoes read beside it. */
    private fun StandbyRun.writing(scope: CoroutineScope): Job =
        scope.launch {
            val stream = pair.client.connection.openStream()
            launch {
                while (true) {
                    when (val read = stream.read(60.seconds).bufferOrNull()) {
                        is ReadBuffer -> read.freeIfNeeded()
                        else -> break
                    }
                }
            }
            while (true) {
                stream.writeAvailableAndFree(line(), 1.seconds)
                pair.feedTimer.until(pair.feedTimer.now() + WRITE_EVERY.inWholeNanoseconds)
            }
        }

    private fun line(): PlatformBuffer =
        BufferPool.io.allocate(LINE.bytes).apply {
            repeat(LINE) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val LINE = 11

        /** The id in use and one spare. */
        const val ONE_SPARE = 2L
        val PEERS_ACK_DELAY = Span(25_000_000L)
        const val NANOS_PER_MILLI = 1_000_000L
        val WRITE_EVERY: Duration = 250.milliseconds
        val SLACK: Duration = 50.milliseconds
    }
}
