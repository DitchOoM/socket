package com.ditchoom.webtransport.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.TestStartMarker
import com.ditchoom.io.testkit.awaitTeardown
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.write
import com.ditchoom.outcome.CloseCode
import com.ditchoom.outcome.CodeOutOfRange
import com.ditchoom.outcome.End
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.PeerSaid
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.TextRefused
import com.ditchoom.outcome.closedWith
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportCloseText
import com.ditchoom.webtransport.WebTransportSession
import com.ditchoom.webtransport.WebTransportSessionCut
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
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * What WebTransport adds to the io stream contracts (draft-ietf-webtrans-http3):
 *
 * - an application's 32-bit error code (the `unsigned long` of the browser's `WebTransportError.streamErrorCode`) reaches the peer
 *   as the same number, whatever the carrier maps it to on the wire: the whole range, including the codes the HTTP/3 mapping skips
 *   around (draft section 4.3: `first + n + floor(n / 0x1e)`);
 * - a session's close (`WT_CLOSE_SESSION`, section 5) ends its streams with the close, its code and its reason, on both sides, and
 *   the session's own ends say the same; an abort says its code and reason the same way;
 * - a close reason past the 1024 bytes the capsule allows is cut to them, and the session closes;
 * - a reset (the server's block threw) is no close, a drain is no end, and who asks later is told the first end.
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

    /**
     * A session that ended in order says `Clean.HandedOver(1)`: nothing is missing, and no engine here sees the acknowledgement of the bytes of
     * its streams (a browser never does; the native session leaves them to its connection's own report). `Confirmed` would say something nobody saw.
     */
    private fun assertClosedInOrder(
        report: ShutdownReport,
        why: String = "an orderly close",
    ) = assertEquals(1, assertIs<ShutdownReport.Clean.HandedOver>(report, "$why: $report").connections, why)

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
                    .acceptEach { stream ->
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
        open().getOrElse { fail("the session opened no stream: $it") }

    /** Why this session opens no stream. */
    private suspend fun WebTransportSession.openRefused(): StreamNotOpened =
        open().fold({ fail("an ended session opened a stream") }, { it })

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
            sessions.client.close()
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
            assertClosedInOrder(sessions.client.close(WebTransportAppErrorCode(7u), said("bye")))
            val cut = reading.cuts.receiveWithin("the stream was never cut")
            val peerEnd = assertIs<End.PeerClosed>(cut.end)
            assertEquals(RawCode(7), peerEnd.code)
            assertEquals(PeerReason.of("bye").toString(), peerEnd.reason.toString())
            assertEquals(RawCode(7), assertIs<End.WeClosed>(sessions.client.awaitEnd()).code)
            for (end in listOf(sessions.server.awaitEnd(), reading.accepted.await())) {
                val theirs = assertIs<End.PeerClosed>(end)
                assertEquals(RawCode(7), theirs.code)
                assertEquals(PeerReason.of("bye").toString(), theirs.reason.toString())
            }
        }

    @Test
    fun aCloseChangesNothingOfASessionThatEndedAlready() =
        run {
            val sessions = rigs.create().sessions()
            sessions.client.close(WebTransportAppErrorCode(5u), said("first"))
            assertIs<End.PeerClosed>(sessions.server.awaitEnd())
            assertClosedInOrder(sessions.server.close(WebTransportAppErrorCode(6u)), "a session its peer closed left nothing")
            assertClosedInOrder(sessions.client.close(WebTransportAppErrorCode(6u)))
            assertEquals(RawCode(5), assertIs<End.PeerClosed>(sessions.server.awaitEnd()).code)
            assertEquals(RawCode(5), assertIs<End.WeClosed>(sessions.client.awaitEnd()).code)
        }

    @Test
    fun anAbortEndsTheSessionWithItsCodeAndReasonAndCutsItsStreams() =
        run {
            val sessions = rigs.create().sessions()
            val reading = readingEvery(sessions.server)
            val stream = sessions.client.openedStream()
            stream.write { writeText("x") }.fold({ }, { fail("the write failed: $it") })
            reading.arrived.receiveWithin()
            sessions.client.abort(WebTransportAppErrorCode(8u), said("given up"))
            assertEquals(RawCode(8), assertIs<End.WeClosed>(sessions.client.awaitEnd()).code)
            assertEquals(RawCode(8), assertIs<End.PeerClosed>(reading.cuts.receiveWithin("the stream was never cut").end).code)
            val theirs = assertIs<End.PeerClosed>(sessions.server.awaitEnd())
            assertEquals(RawCode(8), theirs.code)
            assertEquals(PeerReason.of("given up").toString(), theirs.reason.toString())
        }

    @Test
    fun aServersCloseIsTheClientsPeerClose() =
        run {
            val sessions = rigs.create().sessions()
            assertClosedInOrder(sessions.server.close(WebTransportAppErrorCode(9u), said("server done")))
            assertIs<End.WeClosed>(sessions.server.awaitEnd())
            val end = assertIs<End.PeerClosed>(sessions.client.awaitEnd())
            assertEquals(RawCode(9), end.code)
            assertEquals(PeerReason.of("server done").toString(), end.reason.toString())
        }

    @Test
    fun aServersBlockThatThrowsResetsTheSessionAndIsNoCloseToEitherSide() =
        run {
            val sessions = rigs.create().sessions()
            sessions.failServer()
            assertIs<End.PeerReset>(sessions.client.awaitEnd())
            assertIs<End.Threw>(sessions.server.awaitEnd())
            // A close that comes later says that the session was cut, and by whom.
            val left = assertIs<ShutdownReport.Incomplete>(sessions.client.close()).unfinished
            val cut = assertIs<WebTransportSessionCut>(left.single())
            assertIs<End.PeerReset>(assertIs<UnfinishedWhy.PeerGone>(cut.why).end)
        }

    @Test
    fun aServersDrainIsToldAndTheSessionGoesOnUntilItIsClosed() =
        run {
            val sessions = rigs.create().sessions()
            val reading = readingEvery(sessions.server)
            repeat(2) { sessions.server.drain().fold({ }, { fail("the session had ended: $it") }) }
            sessions.client.awaitDrain().fold({ }, { fail("the session ended instead: $it") })
            val stream = sessions.client.openedStream()
            stream.write { writeText("still here") }.fold({ }, { fail("the write failed: $it") })
            stream.closeWrite().fold({ }, { fail("the finish failed: $it") })
            assertEquals("still here", reading.cuts.receiveWithin("the stream never came").text)
            assertClosedInOrder(sessions.client.close())
            assertIs<End.PeerClosed>(reading.accepted.await())
        }

    @Test
    fun aSessionThatEndsUndrainedAnswersItsEndToWhoWaitsForADrain() =
        run {
            val sessions = rigs.create().sessions()
            val waiting = async { sessions.client.awaitDrain() }
            sessions.server.close(WebTransportAppErrorCode(4u))
            val end = assertIs<End.PeerClosed>(waiting.await().fold({ fail("nobody asked for a drain") }, { it }))
            assertEquals(RawCode(4), end.code)
            assertIs<End.WeClosed>(sessions.server.drain().fold({ fail("an ended session was drained") }, { it }))
        }

    @Test
    fun afterTheCloseEveryOpenAnswersTheEndOfItsSide() =
        run {
            val sessions = rigs.create().sessions()
            val reading = readingEvery(sessions.server)
            sessions.client.close(WebTransportAppErrorCode(3u), said("done"))
            reading.accepted.await()
            val ours = assertIs<StreamNotOpened.ConnectionEnded>(sessions.client.openRefused())
            assertEquals(RawCode(3), assertIs<End.WeClosed>(ours.end).code)
            val theirs = assertIs<StreamNotOpened.ConnectionEnded>(sessions.server.openRefused())
            assertEquals(RawCode(3), assertIs<End.PeerClosed>(theirs.end).code)
        }

    @Test
    fun aTextAtTheLimitIsSentWhole() =
        run {
            val sessions = rigs.create().sessions()
            assertClosedInOrder(sessions.client.close(WebTransportAppErrorCode(1u), said("x".repeat(WebTransportCloseText.MOST_BYTES))))
            val end = assertIs<End.PeerClosed>(sessions.server.awaitEnd())
            assertEquals(RawCode(1), end.code)
            assertEquals(PeerReason.of("x".repeat(WebTransportCloseText.MOST_BYTES)).toString(), end.reason.toString())
        }

    @Test
    fun aTextOneByteOverTheLimitIsRefusedAndNothingWasClosed() =
        run {
            val sessions = rigs.create().sessions()
            val refused = WebTransportCloseText.of("x".repeat(WebTransportCloseText.MOST_BYTES + 1))
            val why = refused.fold({ fail("a text over the limit was made") }, { it })
            val tooLong = assertIs<TextRefused.TooLong>(why)
            assertEquals(WebTransportCloseText.MOST_BYTES + 1, tooLong.bytes)
            assertEquals(WebTransportCloseText.MOST_BYTES, tooLong.most)
            // Nothing was closed: the session still opens a stream, and its close is the first one.
            sessions.client.openedStream()
            assertClosedInOrder(sessions.client.close(WebTransportAppErrorCode(2u)))
            assertEquals(RawCode(2), assertIs<End.PeerClosed>(sessions.server.awaitEnd()).code)
        }

    @Test
    fun aTextMadeFromBytesInABufferIsSentAsItLies() =
        run {
            val sessions = rigs.create().sessions()
            val buffer = BufferFactory.Default.allocate(16.bytes)
            buffer.writeText("caf\u00e9 \u20ac")
            buffer.resetForRead()
            val text = WebTransportCloseText.of(buffer).fold({ it }, { fail("well-formed bytes were refused: $it") })
            assertClosedInOrder(sessions.client.close(WebTransportAppErrorCode(1u), text))
            assertEquals(
                PeerReason.of("caf\u00e9 \u20ac").toString(),
                assertIs<End.PeerClosed>(sessions.server.awaitEnd()).reason.toString(),
            )
        }

    @Test
    fun theReceiverReadsAKnownCodeOfItsOwnTypeAndAnUnknownNumberAsTheNumber() =
        run {
            val known = rigs.create().sessions()
            assertClosedInOrder(known.client.close(TestClose.Done))
            assertEquals(TestClose.Done, assertIs<PeerSaid.Known<TestClose>>(known.server.awaitEnd().closedWith<TestClose>()).code)
            assertEquals(PeerSaid.NoClose, known.client.awaitEnd().closedWith<TestClose>())

            val unknown = rigs.create().sessions()
            assertClosedInOrder(unknown.server.close(WebTransportAppErrorCode(99u)))
            assertEquals(99L, assertIs<PeerSaid.Unknown>(unknown.client.awaitEnd().closedWith<TestClose>()).wire)
        }

    @Test
    fun aCodeAbove32BitsIsRefusedBeforeAnythingIsSent() =
        run {
            val sessions = rigs.create().sessions()
            assertFailsWith<CodeOutOfRange> { sessions.client.close(TestClose.TooBig) }
            assertFailsWith<CodeOutOfRange> { sessions.client.abort(TestClose.TooBig) }
            // Still open: the first real close is the one that counts.
            assertClosedInOrder(sessions.client.close(TestClose.Done))
            assertEquals(TestClose.Done, assertIs<PeerSaid.Known<TestClose>>(sessions.server.awaitEnd().closedWith<TestClose>()).code)
        }

    private enum class TestClose(
        override val code: Long,
    ) : CloseCode {
        Done(7),
        TooBig(1L shl 32),
    }

    private fun said(text: String): WebTransportCloseText = WebTransportCloseText.of(text).fold({ it }, { fail("a text was refused: $it") })

    private companion object {
        val WAIT = 10.seconds

        /** The most a WT_CLOSE_SESSION reason may carry (draft-ietf-webtrans-http3 section 5). */
    }
}
