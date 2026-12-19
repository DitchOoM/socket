@file:OptIn(RecordsRealBytes::class, ExperimentalCoroutinesApi::class, InternalSocketApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.http.h1.Http1Protocol
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.sansio.testkit.replayTest
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A recording made through the real pooled client (`HttpSettings.withReplay`) plays back the same on the test kit's
 * [Http1Protocol]: the pooled connection and the replay are one session class, so what a live call is told is what a
 * replayed one is told.
 */
class ReplayThroughHttpTest {
    private val memory = BufferFactory.managed()
    private val recorder: Recorder<FromStart> = Recorder(8.MiB, WhenFull.Stop)

    private fun origin(
        pump: (HttpSettings) -> HttpSettings = { it },
        maxConnections: Int = 6,
    ) = Origin(maxConnections = maxConnections, settings = { pump(it.withReplay(recorder)) })

    /** Saves what was recorded, plays the file, and asks for the same: [calls] calls were repeated and answered as they were. */
    private fun assertPlaysTheSame(calls: Int) {
        val file = recorder.recording().encode(memory, Http1Protocol(memory).name, RealBytesOnCi.Allow)
        try {
            replayTest(recordingOf(file), Http1Protocol(memory)) { played ->
                played.assertSameAsRecorded()
                assertEquals(calls, played.calls.size, "$played")
            }
        } finally {
            recorder.release()
        }
    }

    @Test
    fun aGetWhoseResponseArrivesInTwoPiecesPlaysTheSame() =
        runTest {
            val o = origin()
            val call = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 5\r\n\r\nhe")
            runCurrent()
            link.feed("llo")
            assertEquals("hello", call.await().value())
            o.http.endNow()
            assertPlaysTheSame(calls = 1)
        }

    @Test
    fun aCallMadeBeforeItsConnectionIsRunningIsKept() =
        runTest {
            // The pump is started later than the call: the call is placed on a session that is not running yet.
            val o = origin(pump = { it.withDispatcher(StandardTestDispatcher(testScheduler)) })
            val call = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            runCurrent()
            link.requestLine()
            link.feed(Origin.ok("one"))
            runCurrent()
            assertEquals("one", call.await().value())
            o.http.endNow()
            assertPlaysTheSame(calls = 1)
        }

    @Test
    fun aReusedConnectionPlaysBothCallsTheSame() =
        runTest {
            val o = origin()
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            link.feed(Origin.ok("one"))
            assertEquals("one", first.await().value())
            val second = async { o.post("/b", "payload") }
            runCurrent()
            link.requestLine()
            link.feed(Origin.ok("two"))
            assertEquals("two", second.await().value())
            assertEquals(1, o.net.dials, "one connection carried both")
            o.http.endNow()
            assertPlaysTheSame(calls = 2)
        }

    @Test
    fun aCancelledCallPlaysTheSame() =
        runTest {
            val o = origin(maxConnections = 1)
            val gone = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            gone.cancel()
            runCurrent()
            assertTrue(link.isEnded, "a connection with an unread response is ended")
            val next = async { o.get("/b") }
            runCurrent()
            o.open().feed(Origin.ok("b"))
            assertEquals("b", next.await().value())
            o.http.endNow()
            assertPlaysTheSame(calls = 2)
        }

    @Test
    fun aConnectionLostInTheMiddleOfAResponsePlaysTheSame() =
        runTest {
            val o = origin()
            val call = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 10\r\n\r\nabc")
            runCurrent()
            link.finish()
            call.await().failure()
            o.http.endNow()
            assertPlaysTheSame(calls = 1)
        }

    @Test
    fun aResponseTheMachineRefusesIsToldTheSameLiveAndInReplay() =
        runTest {
            val o = origin()
            val call = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: ten\r\n\r\n")
            call.await().failure()
            o.http.endNow()
            assertPlaysTheSame(calls = 1)
        }

    @Test
    fun oneRecorderKeepsWhatObserveShowsAndWhatReplayNeeds() =
        runTest {
            val config = TransportConfig.Default.observe(AllLayers.Info, recorder)
            val o = Origin(settings = { it.withReplay(recorder) }, watching = config.watch)
            val call = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            link.feed(Origin.ok("one"))
            assertEquals("one", call.await().value())
            o.http.endNow()
            val observed =
                recorder.recording().all.count {
                    it.fact is com.ditchoom.sansio.Observed &&
                        it.fact !is com.ditchoom.sansio.ReplayFact
                }
            assertTrue(observed > 0, "the observer's facts are in the same recording")
            assertPlaysTheSame(calls = 1)
        }
}
