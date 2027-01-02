package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseText
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/**
 * What a close says to the peer (RFC 9000 section 19.19): the app's own code and reason after a close or an abort of the app's, QUIC's NO_ERROR after
 * one the library or an owner asked for. On a real client and server, on virtual time.
 */
class CloseWordsVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout(assertIs<IdleTimeout.After.Made.Ok>(IdleTimeout.After.of(30.seconds)).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    /** What the client's end is to the server, and to itself, once [closes] ran. */
    private fun ends(
        closes: suspend QuicConnection.() -> Unit,
        judge: (ours: QuicConnectionEnd, theirs: QuicConnectionEnd) -> Unit,
    ) = VirtualPair.with(options) { pair ->
        val server = pair.accept().public()
        val client = pair.client.connection.public()
        // The handshake is confirmed: from here one packet carries the app's close.
        pair.runFor(1.seconds)
        val closing = launch { client.closes() }
        val ours = async { client.awaitQuicEnd() }
        val theirs = async { server.awaitQuicEnd() }
        pair.runUntil { closing.isCompleted && ours.isCompleted && theirs.isCompleted }
        judge(ours.await(), theirs.await())
    }

    private fun assertSaid(
        code: Int,
        reason: String,
        closes: suspend QuicConnection.() -> Unit,
    ) = ends(closes) { ours, theirs ->
        assertEquals<QuicConnectionEnd>(QuicConnectionEnd.Closed.ByUs.App(QuicError.ApplicationError(code.toLong())), ours)
        assertEquals<QuicConnectionEnd>(QuicConnectionEnd.Closed.ByPeer.App(QuicAppErrorCode(code.toLong()), reason), theirs)
    }

    @Test
    fun aCloseSaysTheAppsCodeAndReason() =
        assertSaid(7, "all done") { assertSame(ShutdownReport.Clean.Confirmed, close(QuicAppErrorCode(7), said("all done"))) }

    @Test
    fun aCloseWithNothingToSaySaysCodeZero() = assertSaid(0, "") { assertSame(ShutdownReport.Clean.Confirmed, close()) }

    @Test
    fun anAbortSaysTheAppsCodeAndReason() = assertSaid(9, "given up") { abort(QuicAppErrorCode(9), said("given up")) }

    @Test
    fun aTextCutOnPurposeIsCutBetweenTwoCharacters() =
        assertSaid(1, "\u20AC".repeat(170)) {
            abort(QuicAppErrorCode(1), QuicCloseText.cut("\u20AC".repeat(400)).getOrElse { error("refused: $it") })
        }

    @Test
    fun theFirstCloseGivesTheWords() =
        assertSaid(1, "first") {
            abort(QuicAppErrorCode(1), said("first"))
            abort(QuicAppErrorCode(2), said("second"))
            assertSame(ShutdownReport.Clean.Confirmed, close(QuicAppErrorCode(3), said("third")))
        }

    @Test
    fun aCloseTheLibraryAsksForIsNoWordOfTheApps() =
        ends({ closeAs(Shutdown.Graceful(), CloseAsker.Library, UnfinishedWhy.Immediate).let { } }) { ours, theirs ->
            assertEquals<QuicConnectionEnd>(QuicConnectionEnd.Closed.ByUs.App(QuicError.NoError), ours)
            assertEquals(0L, assertIs<QuicConnectionEnd.Closed.ByPeer.Protocol>(theirs).error.code)
        }

    private fun said(text: String): QuicCloseText = QuicCloseText.of(text).getOrElse { error("refused: $it") }
}
