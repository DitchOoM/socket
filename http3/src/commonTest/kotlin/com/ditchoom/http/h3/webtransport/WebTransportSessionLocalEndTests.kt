package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.bytes
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.closeCapsule
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.http.h3.drainCapsule
import com.ditchoom.http.h3.runSession
import com.ditchoom.http.h3.utf8
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceUntilIdle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/** Layer 1, draft-17 §6: every way this side ends a session, and drain, as values and what went on the wire. */
class WebTransportSessionLocalEndTests {
    private val gone = WebTransportWire.WT_SESSION_GONE

    private fun close(
        code: UInt,
        reason: String,
    ) = (WebTransportClose.of(code, reason) as WebTransportCloseOf.Made).close

    @Test
    fun aLocalCloseSendsTheCloseCapsuleWithTheFinInOneWriteAndEndsTheSessionByLocal() =
        recordedTest {
            val running = runSession()
            val control = running.control.await()
            val asked = close(42u, "done")

            assertEquals(WebTransportCloseOutcome.Closed, control.close(asked))
            assertEquals(WebTransportSessionEnd.ByLocal(asked), running.end.await())
            assertEquals(
                listOf(EndpointDid.Wrote(dataFrame(closeCapsule(42, utf8("done"))), fin = true), EndpointDid.Stopped(gone)),
                running.peer.did,
            )
            assertEquals(0, running.table.size)
            assertEquals(0, running.counted.outstanding())
        }

    @Test
    fun aBlockThatReturnsClosesTheSessionCleanlyWithACapsuleAndFin() =
        recordedTest {
            val running = runSession { }

            assertEquals(WebTransportSessionEnd.ByLocal(WebTransportClose.Clean), running.end.await())
            assertEquals(EndpointDid.Wrote(dataFrame(closeCapsule(0)), fin = true), running.peer.did.first())
        }

    @Test
    fun aBlockThatThrowsAbortsTheSessionWithWhatItThrewAndResetsWithInternalError() =
        recordedTest {
            val thrown = IllegalStateException("the application failed")
            val running = runSession { throw thrown }

            val end = assertIs<WebTransportSessionEnd.AbortedByLocal>(running.end.await())
            assertSame(thrown, assertIs<WebTransportAbort.HandlerFailed>(end.why).thrown)
            val internal = Http3ErrorCode.INTERNAL_ERROR
            assertEquals(listOf(EndpointDid.Reset(internal), EndpointDid.Stopped(internal)), running.peer.did)
        }

    @Test
    fun aCancelledSessionAbortsAsCancelledAndResetsWithRequestCancelled() =
        recordedTest {
            val running = runSession { awaitCancellation() }
            running.control.await()
            running.end.cancel()
            assertFailsWith<CancellationException> { running.end.await() }

            val cancelled = WebTransportSessionEnd.AbortedByLocal(WebTransportAbort.Cancelled)
            assertEquals(SessionState.Ended(cancelled), running.session.state())
            val code = Http3ErrorCode.REQUEST_CANCELLED
            assertEquals(listOf(EndpointDid.Reset(code), EndpointDid.Stopped(code)), running.peer.did)
            assertEquals(0, running.table.size)
        }

    @Test
    fun aSecondCloseAnswersTheFirstsEndAndSendsNothingMore() =
        recordedTest {
            val running = runSession()
            val control = running.control.await()
            val first = close(1u, "first")

            assertEquals(WebTransportCloseOutcome.Closed, control.close(first))
            assertEquals(
                WebTransportCloseOutcome.EndedFirst(WebTransportSessionEnd.ByLocal(first)),
                control.close(close(2u, "second")),
            )
            running.end.await()
            assertEquals(1, running.peer.did.count { it is EndpointDid.Wrote })
        }

    @Test
    fun drainSendsOneDrainCapsuleKeepsTheSessionUsableAndASecondAskSendsNothing() =
        recordedTest {
            val running = runSession()
            val control = running.control.await()

            assertEquals(WebTransportDrainAsk.Asked, control.drain())
            assertEquals(WebTransportDrainAsk.AlreadyAsked, control.drain())
            assertEquals(SessionState.Draining(DrainBy.Local), control.state())
            assertEquals(WebTransportDrain.Asked(DrainBy.Local), control.awaitDrain())
            advanceUntilIdle()
            assertEquals<List<EndpointDid>>(listOf(EndpointDid.Wrote(dataFrame(drainCapsule), fin = false)), running.peer.did)

            assertEquals(WebTransportCloseOutcome.Closed, control.close())
            assertEquals(2, running.peer.did.count { it is EndpointDid.Wrote })
        }

    @Test
    fun aSecondAskStaysAlreadyAskedWhenThePeersEndOvertookIt() =
        recordedTest {
            val running = runSession()
            val control = running.control.await()
            assertEquals(WebTransportDrainAsk.Asked, control.drain())
            // The forced interleaving behind the alpha06 dry-run red: the peer answers the first ask with its end before the second ask.
            running.peer.fin()
            val end = running.end.await()

            assertEquals(WebTransportDrainAsk.AlreadyAsked, control.drain())
            assertIs<WebTransportSessionEnd.ByPeer>(end)
        }

    @Test
    fun drainAfterTheEndAnswersTheEnd() =
        recordedTest {
            val running = runSession()
            val control = running.control.await()
            control.close()

            assertEquals(WebTransportDrainAsk.Ended(WebTransportSessionEnd.ByLocal(WebTransportClose.Clean)), control.drain())
            assertEquals(WebTransportDrain.Ended(WebTransportSessionEnd.ByLocal(WebTransportClose.Clean)), control.awaitDrain())
        }

    @Test
    fun aCloseAfterThePeerEndedAnswersThePeersEnd() =
        recordedTest {
            val running = runSession()
            running.peer.fin()
            val end = running.end.await()

            assertEquals(WebTransportCloseOutcome.EndedFirst(end), running.control.await().close())
        }

    @Test
    fun aCloseWhoseCapsuleQuicRefusesEndsTheSessionByLocalAndSaysSo() =
        recordedTest {
            val running = runSession()
            val refusal = Gone.ConnectionEnded(QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.NoError))
            running.stream.send.refuseWith = refusal

            assertEquals(WebTransportCloseOutcome.ClosedUnsent(CloseUnsent.Refused(refusal)), running.control.await().close())
            assertEquals(WebTransportSessionEnd.ByLocal(WebTransportClose.Clean), running.end.await())
        }

    @Test
    fun aCloseReasonOver1024Utf8BytesDoesNotConstruct() {
        assertEquals(WebTransportCloseOf.ReasonTooLong(1026.bytes), WebTransportClose.of(0u, "é".repeat(513)))
        assertIs<WebTransportCloseOf.Made>(WebTransportClose.of(0u, "é".repeat(512)))
    }
}
