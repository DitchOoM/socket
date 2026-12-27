@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.bytes
import com.ditchoom.http.Method
import com.ditchoom.http.Silent
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * One HTTP/2 connection with an answer its app does not read ([HELD]), and another call on it ([OTHER]). The held answer is no excuse for a
 * server that says nothing to the other call. Only while what apps hold leaves the link no memory to read into is the wait not the server's.
 */
class HeldAnswerSilenceTest {
    private val rig = ClientRig(settings = { it.withH2(it.h2.withConnectionWindow(WINDOW.bytes)) })
    private val request = HttpRequest.of(Method.Get, "$A/x")
    private val back = CompletableDeferred<Unit>()

    /** A call that holds [bytes] of its answer unread until [back], on a link that reads nothing meanwhile when [starved]. */
    private fun TestScope.holding(
        bytes: Int,
        starved: Boolean = true,
    ): Pair<Deferred<HttpResult<Long>>, Http2Peer> {
        val held =
            async {
                rig.http.send(request) {
                    back.await()
                    var read = 0L
                    body.readEach {
                        read += remaining
                        skip()
                    }
                    read
                }
            }
        runCurrent()
        val server = peer(rig, A)
        server.head(HELD)
        server.data(HELD, ByteArray(bytes))
        runCurrent()
        assertTrue(bytes < WINDOW / 2 || server.wrote(WINDOW_UPDATE).any { it.stream == 0 }, "the connection's credit is back, read or not")
        if (starved) server.readsStarve(true)
        return held to server
    }

    private fun TestScope.other(): Deferred<HttpResult<Unit>> {
        val call =
            async {
                rig.http.send(request) {
                    body.readEach { }
                    Unit
                }
            }
        runCurrent()
        return call
    }

    /** The app reads what it held, which gives the link its memory again. */
    private fun TestScope.readsOn(server: Http2Peer) {
        back.complete(Unit)
        server.readsStarve(false)
        runCurrent()
    }

    @Test
    fun aCallIsNotSilentWhileWhatIsHeldLeavesNoRoomToRead() =
        runTest {
            val (held, server) = holding(WINDOW)
            val other = other()
            repeat(6) { pass(rig, 11.seconds) }
            assertFalse(other.isCompleted, "nothing the server sends is read")
            assertTrue(server.wrote(PING).isEmpty(), "nor would its answer to a PING be")
            readsOn(server)
            server.head(OTHER)
            server.data(OTHER, "late", end = true)
            server.data(HELD, "", end = true)
            runCurrent()
            assertIs<HttpResult.Success<*>>(other.await())
            assertEquals(WINDOW.toLong(), held.await().success())
            rig.cut()
        }

    @Test
    fun aServerThatStaysSilentOnceItHasRoomIsCutALimitLater() =
        runTest {
            val (held, server) = holding(WINDOW, starved = false)
            val other = other()
            server.head(OTHER)
            runCurrent()
            server.readsStarve(true)
            pass(rig, 1.minutes)
            readsOn(server)
            pass(rig, 9.seconds)
            assertFalse(other.isCompleted, "it has had room for 9 s")
            pass(rig, 1.seconds)
            val why = assertIs<End.Lost>(assertIs<HttpResult.Incomplete>(other.await()).why)
            assertEquals(LossKind.CallSilent, why.why)
            held.cancel()
            rig.cut()
        }

    @Test
    fun aServerIsSilentBesideAnAnswerNobodyReads() =
        runTest {
            val (held, server) = holding(WINDOW, starved = false)
            val other = other()
            server.head(OTHER)
            runCurrent()
            pass(rig, 10.seconds)
            val why = assertIs<End.Lost>(assertIs<HttpResult.Incomplete>(other.await()).why)
            assertEquals(LossKind.CallSilent, why.why)
            assertFalse(held.isCompleted)
            held.cancel()
            rig.cut()
        }

    /** An app that reads one answer slowly, so that the link stops reading and goes on, and a call the server says nothing to. */
    @Test
    fun theTimesInWhichTheServerWasReadAddUp() =
        runTest {
            val (held, server) = holding(WINDOW)
            val other = other()
            var read = 0
            // Each time what it sends is read for 3 s, and then not for 4 s.
            while (!other.isCompleted) {
                assertTrue(read <= 20, "it was read for $read s in all, and said nothing")
                server.readsStarve(false)
                repeat(3) {
                    pass(rig, 1.seconds)
                    read++
                    if (read < 10) assertFalse(other.isCompleted, "it was read for $read s in all")
                }
                server.readsStarve(true)
                repeat(4) { pass(rig, 1.seconds) }
            }
            assertIs<Silent>(assertIs<HttpResult.NoResponse>(other.await()).why)
            held.cancel()
            rig.cut()
        }

    @Test
    fun theHeadIsNotWaitedForMeanwhileEither() =
        runTest {
            val (held, server) = holding(WINDOW)
            val other = other()
            pass(rig, 1.minutes)
            assertFalse(other.isCompleted)
            readsOn(server)
            pass(rig, 9.seconds)
            assertFalse(other.isCompleted)
            pass(rig, 1.seconds)
            assertIs<Silent>(assertIs<HttpResult.NoResponse>(other.await()).why)
            held.cancel()
            rig.cut()
        }

    @Test
    fun readsThatGaveUpMeanwhileDoNotAddUp() =
        runTest {
            val (held, server) = holding(WINDOW, starved = false)
            val steps = List(6) { CompletableDeferred<Unit>() }
            val other =
                async {
                    rig.http.send(request) {
                        for (step in steps) {
                            body.read(Deadline.Within(4.seconds)) { skip() }.let { }
                            step.await()
                        }
                    }
                }
            runCurrent()
            server.head(OTHER)
            runCurrent()
            server.readsStarve(true)

            fun wait(step: CompletableDeferred<Unit>) {
                testScheduler.advanceTimeBy(4.seconds)
                pass(rig, 4.seconds)
            }
            for (step in steps.take(3)) {
                wait(step)
                if (step !== steps[2]) step.complete(Unit)
                runCurrent()
            }
            readsOn(server)
            // Away for longer than the limit with the link reading, then two reads of 4 s, and a third.
            pass(rig, 1.minutes)
            val cut = ArrayList<Boolean>()
            for (i in 2..4) {
                steps[i].complete(Unit)
                runCurrent()
                wait(steps[i + 1])
                cut += server.wrote(RST_STREAM).any { it.stream == OTHER }
            }
            assertEquals(listOf(false, false, true), cut, "8 s of waiting for a server that is read, then 12 s")
            steps.last().complete(Unit)
            other.await().let { }
            held.cancel()
            rig.cut()
        }

    private companion object {
        /** The least a connection's window can be. */
        const val WINDOW = 65_535
        const val HELD = 1
        const val OTHER = 3
        const val RST_STREAM = 0x3
        const val PING = 0x6
        const val WINDOW_UPDATE = 0x8
    }
}
