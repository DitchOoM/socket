@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.http.api.HttpResult
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** HTTP/2: an answer its block does not read stops its own stream and no other call of the connection. */
class HeldDownloadsTest {
    @Test
    fun sixteenPausedDownloadsStopNoOtherCall() = runTest { HeldDownloads(this, windowsOf(16.KiB)).pausedOnesStopNobody(16) }

    @Test
    fun ninetyNinePausedDownloadsStopNoOtherCall() = runTest { HeldDownloads(this, windowsOf(16.KiB)).pausedOnesStopNobody(99) }

    /** Every place taken by an answer that is whole and not read: the next call waits as for a stream, and goes on when one of them is read. */
    @Test
    fun answersThatAreWholeAndUnreadAreBoundedAndReadingOneLetsTheNextCallOn() =
        runTest {
            val on = HeldDownloads(this, windowsOf(64.KiB).withMaxConcurrentStreams(4))
            val held = List(4) { on.holds("/exact") }
            for (one in held) assertEquals(on.window.inWholeBytes, one.taken())
            val next = on.holds("/small")
            delay(5.seconds)
            assertFalse(next.began, "four windows are held, and four streams are the most there are")
            held[0].wholeOf(on.window.inWholeBytes)
            runCurrent()
            assertEquals(HeldDownloads.SMALL, next.taken(), "a place is free again")
            next.wholeOf(HeldDownloads.SMALL)
            for (one in held.drop(1)) one.wholeOf(on.window.inWholeBytes)
        }

    /** A paused download runs no clock, and takes none from a call beside it. */
    @Test
    fun aPausedDownloadIsNotSilentAndNeitherIsACallBesideIt() =
        runTest {
            val on = HeldDownloads(this, windowsOf(64.KiB))
            val paused = List(20) { on.holds() }
            repeat(5) {
                delay(1.minutes)
                on.completesAtOnce("/big", on.content)
            }
            for (one in paused) one.wholeOf(on.content)
        }

    /**
     * An owner that lets a connection hold less than its windows: what nobody reads takes all of it, and then nothing the server sends is
     * read. That is no silence of the server's, and the calls go on when it is read.
     */
    @Test
    fun aCallIsNotSilentWhileWhatIsHeldLeavesNoRoomToRead() =
        runTest {
            val on = HeldDownloads(this, windowsOf(64.KiB), TransportConfig.Default.withHeldBytes(256.KiB))
            val paused = List(6) { on.holds() }
            val other = async { on.http.get("http://files.test/small") { } }
            delay(5.minutes)
            assertFalse(other.isCompleted, "nothing the server sends is read")
            for (one in paused) one.reads.complete(Unit)
            for (one in paused) one.wholeOf(on.content)
            assertIs<HttpResult.Success<*>>(other.await())
        }

    /** A deadline of the app's own passes while nothing is read: the server is not asked for a sign of life it could not give. */
    @Test
    fun aCallThatGivesUpWhileNothingIsReadDoesNotEndTheConnection() =
        runTest {
            val on = HeldDownloads(this, windowsOf(64.KiB), TransportConfig.Default.withHeldBytes(256.KiB))
            val paused = List(6) { on.holds() }
            val other = async { on.http.get("http://files.test/small") { } }
            delay(30.seconds)
            other.cancel()
            delay(5.minutes)
            for (one in paused) one.reads.complete(Unit)
            for (one in paused) one.wholeOf(on.content)
        }

    /** What paused downloads take is the memory of their windows, and all of it comes back: read, left, cancelled and cut. */
    @Test
    fun whatIsHeldIsTheWindowsMemoryAndGoesBack() =
        runTest {
            val memory = CountedMemory()
            // More room than these windows need, by its owner's word: nothing is moved together.
            val on = HeldDownloads(this, windowsOf(64.KiB), TransportConfig.Default.withBufferFactory(memory).withHeldBytes(65.MiB))
            on.completesAtOnce()
            val before = memory.heldBytes
            val paused = List(40) { on.holds() }
            for (one in paused) assertEquals(on.window.inWholeBytes, one.taken())
            // Read buffers are filled but for a sixteenth, and one is being filled.
            val held = memory.heldBytes - before
            assertTrue(held <= (40 * 16 / 15 + 1) * on.window.inWholeBytes, "$held bytes hold 40 windows; ${memory.held} buffers")
            for (one in paused.take(10)) one.wholeOf(on.content)
            for (one in paused.drop(10).take(10)) one.call.cancel()
            runCurrent()
            on.completesAtOnce("/big", on.content)
            on.http.shutdown(Shutdown.Immediate).let { }
            for (one in paused.drop(20)) one.reads.complete(Unit)
            runCurrent()
            assertTrue(paused.all { it.call.isCompleted })
            assertEquals(0, memory.held, "nothing is held once the client is over")
        }
}
