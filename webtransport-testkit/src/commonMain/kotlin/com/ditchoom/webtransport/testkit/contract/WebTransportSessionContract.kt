package com.ditchoom.webtransport.testkit.contract

import com.ditchoom.buffer.writeText
import com.ditchoom.io.Arrival
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.TestStartMarker
import com.ditchoom.io.testkit.awaitTeardown
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.RawCode
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportCloseInfo
import com.ditchoom.webtransport.WebTransportException
import com.ditchoom.webtransport.WebTransportFailure
import com.ditchoom.webtransport.WebTransportSession
import com.ditchoom.webtransport.WebTransportStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * What WebTransport adds to the io stream contracts (draft-ietf-webtrans-http3):
 *
 * - an application's 32-bit error code (the `unsigned long` of the browser's `WebTransportError.streamErrorCode`) reaches the peer
 *   as the same number, whatever the carrier maps it to on the wire: the whole range, including the codes the HTTP/3 mapping skips
 *   around (draft section 4.3: `first + n + floor(n / 0x1e)`);
 * - a session's close (`WT_CLOSE_SESSION`, section 5) ends its streams with the close, its code and its reason, on both sides, and
 *   the session's own ends say the same;
 * - a close reason past the 1024 bytes the capsule allows is refused as a typed failure, and the session goes on.
 *
 * Runs on the JUnit Platform and on Kotlin/Native alike (kotlin.test).
 */
abstract class WebTransportSessionContract(
    private val rigs: ContractFactory<WebTransportContractRig>,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun run(body: suspend CoroutineScope.() -> Unit): TestResult {
        // Made before the coroutine starts: inside it, the frames name the machinery and not the test that called.
        TestStartMarker.record(Throwable())
        return runTest {
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                try {
                    body()
                } finally {
                    // Awaited: the test is over however it ended, and the next starts from nothing left open.
                    awaitTeardown { rigs.dispose() }
                }
            }
        }
    }

    private class Cut(
        val text: String,
        val end: End,
    )

    /** What [readingEvery] saw: [arrived] once per stream when it came, [cuts] once per stream when it ended, [accepted] when the loop did. */
    private class Reading(
        val arrived: Channel<Unit>,
        val cuts: Channel<Cut>,
        val accepted: kotlinx.coroutines.Deferred<End>,
    )

    // Each accepted stream is read to its end INSIDE the block (a stream lives as long as it).
    private fun CoroutineScope.readingEvery(session: WebTransportSession): Reading {
        val arrived = Channel<Unit>(Channel.UNLIMITED)
        val cuts = Channel<Cut>(Channel.UNLIMITED)

        @Suppress("LAUNCH_WITHOUT_END") // Who receives from the two runs in this scope and ends with it.
        val accepted =
            async {
                session
                    .acceptEach { arrival ->
                        val stream = assertIs<Arrival.Confirmed<WebTransportStream>>(arrival).stream
                        arrived.send(Unit)
                        val all = StringBuilder()
                        val end = stream.readEach { all.append(readString()) }
                        cuts.send(Cut(all.toString(), end))
                    }.also {
                        arrived.close()
                        cuts.close()
                    }
            }
        return Reading(arrived, cuts, accepted)
    }

    // A wait that fails the test with [what] when nothing came in time, instead of waiting out the test's own limit.
    private suspend fun <T : Any> Channel<T>.receiveWithin(what: String = "the peer never saw the stream"): T =
        when (val got = withTimeoutOrNull(WAIT) { receive() }) {
            null -> fail(what)
            else -> got
        }

    private suspend fun WebTransportSession.openedStream(): WebTransportStream =
        when (val opened = open()) {
            is StreamOpen.Opened -> opened.stream
            is StreamOpen.NotOpened -> fail("the session opened no stream: $opened")
        }

    @Test
    fun everyApplicationCodeReachesThePeerAsTheSameNumber() =
        run {
            val sessions = rigs.create().sessions()
            val reading = readingEvery(sessions.server)
            val codes = listOf(0u, 1u, 0x1du, 0x1eu, 0x1fu, 0x3bu, 0x3cu, 0x3du, 0xFFFFu, 0x7FFFFFFFu, 0xFFFFFFFEu, 0xFFFFFFFFu)
            for (code in codes) {
                val stream = sessions.client.openedStream()
                stream.write { writeText("x") }.fold({ }, { fail("the write failed: $it") })
                // A reset drops what the stream has not sent yet, header included: the peer must have the stream before it.
                reading.arrived.receiveWithin()
                stream.reset(WebTransportAppErrorCode(code))
                val cut = reading.cuts.receiveWithin("the peer's read never ended after the reset with $code")
                val reset = assertIs<End.PeerReset>(cut.end, "the end the peer read after the reset with $code")
                assertEquals(RawCode(code.toLong()), reset.code, "the code the peer read after the reset with $code")
            }
            // The accept loop is a child of this test: it ends with the session.
            sessions.client.close(0u, "")
            reading.accepted.await()
        }

    @Test
    fun aSessionsCloseEndsItsStreamsWithTheCloseCodeAndReason() =
        run {
            val sessions = rigs.create().sessions()
            val reading = readingEvery(sessions.server)
            val stream = sessions.client.openedStream()
            stream.write { writeText("x") }.fold({ }, { fail("the write failed: $it") })
            // The server has the stream before the session ends, so the cut is the close's and not a stream never seen.
            reading.arrived.receiveWithin()
            sessions.client.close(7u, "bye")
            val cut = reading.cuts.receiveWithin("the stream was never cut")
            val peerEnd = assertIs<End.PeerClosed>(cut.end)
            assertEquals(RawCode(7), peerEnd.code)
            assertEquals(PeerReason.of("bye").toString(), peerEnd.reason.toString())
            assertEquals(WebTransportCloseInfo(7u, "bye"), sessions.server.awaitClosed())
            assertEquals(WebTransportCloseInfo(7u, "bye"), sessions.client.awaitClosed())
            assertTrue(sessions.server.isClosed && sessions.client.isClosed)
            assertIs<End.WeClosed>(sessions.client.awaitEnd())
            assertIs<End.PeerClosed>(reading.accepted.await())
        }

    @Test
    fun afterTheCloseEveryOpenAnswersTheEndOfItsSide() =
        run {
            val sessions = rigs.create().sessions()
            val reading = readingEvery(sessions.server)
            sessions.client.close(3u, "done")
            reading.accepted.await()
            val ours = assertIs<StreamOpen.NotOpened.ConnectionEnded>(sessions.client.open())
            assertEquals(RawCode(3), assertIs<End.WeClosed>(ours.end).code)
            val theirs = assertIs<StreamOpen.NotOpened.ConnectionEnded>(sessions.server.open())
            assertEquals(RawCode(3), assertIs<End.PeerClosed>(theirs.end).code)
        }

    @Test
    fun aCloseReasonPastTheCapsuleLimitIsRefusedAndTheSessionGoesOn() =
        run {
            val sessions = rigs.create().sessions()
            val refused = assertFailsWith<WebTransportException> { sessions.client.close(1u, "x".repeat(MOST_REASON_BYTES + 1)) }
            assertIs<WebTransportFailure.CloseReasonTooLong>(refused.failure)
            assertFalse(sessions.client.isClosed, "a refused close leaves the session open")
            val stream = sessions.client.openedStream()
            stream.write { writeText("still here") }.fold({ }, { fail("the write failed: $it") })
        }

    private companion object {
        val WAIT = 10.seconds

        /** The most a WT_CLOSE_SESSION reason may carry (draft-ietf-webtrans-http3 section 5). */
        const val MOST_REASON_BYTES = 1024
    }
}
