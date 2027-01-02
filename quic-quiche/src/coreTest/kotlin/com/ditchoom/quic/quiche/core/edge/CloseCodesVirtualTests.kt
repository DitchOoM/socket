package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.CloseCode
import com.ditchoom.outcome.CodeOutOfRange
import com.ditchoom.outcome.End
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.PeerSaid
import com.ditchoom.outcome.closedWith
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseText
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.asEnd
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/**
 * An app closes with its own typed code, and the peer reads it back as that type, on a real client and server (quiche on both) on virtual time. Text
 * goes only in the reason phrase, at the limit whole and over it refused before anything closes.
 */
class CloseCodesVirtualTests {
    private enum class ChatClose(
        override val code: Long,
    ) : CloseCode {
        UserLeft(1),
        TooManyMessages(2),
        Beyond(1L shl 62),
    }

    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout(assertIs<IdleTimeout.After.Made.Ok>(IdleTimeout.After.of(30.seconds)).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    private enum class Closer { Client, Server }

    /** The end each side has once [by] ran [closes], as the words every transport uses: (the closer's own, the other's). */
    private fun ends(
        by: Closer,
        closes: suspend QuicConnection.() -> Unit,
        judge: (ours: End, theirs: End, theirsRaw: QuicConnectionEnd) -> Unit,
    ) = VirtualPair.with(options) { pair ->
        val server = pair.accept().public()
        val client = pair.client.connection.public()
        pair.runFor(1.seconds)
        val closer = if (by == Closer.Client) client else server
        val other = if (by == Closer.Client) server else client
        val closing = launch { closer.closes() }
        val ours = async { closer.awaitQuicEnd() }
        val theirs = async { other.awaitQuicEnd() }
        pair.runUntil { closing.isCompleted && ours.isCompleted && theirs.isCompleted }
        judge(ours.await().asEnd(), theirs.await().asEnd(), theirs.await())
    }

    private fun said(text: String): QuicCloseText = QuicCloseText.of(text).getOrElse { error("refused: $it") }

    @Test
    fun aKnownCodeTheClientClosedWithIsReadByTheServerAsItsOwnType() =
        ends(Closer.Client, { assertSame(ShutdownReport.Clean.Confirmed, close(ChatClose.TooManyMessages)) }) { ours, theirs, _ ->
            assertEquals(2L, assertIs<End.WeClosed>(ours).code.let { (it as com.ditchoom.outcome.WireCode).wire })
            assertSame(ChatClose.TooManyMessages, assertIs<PeerSaid.Known<ChatClose>>(theirs.closedWith<ChatClose>()).code)
            assertSame(PeerSaid.NoClose, ours.closedWith<ChatClose>())
        }

    @Test
    fun aKnownCodeTheServerClosedWithIsReadByTheClientAsItsOwnType() =
        ends(Closer.Server, { assertSame(ShutdownReport.Clean.Confirmed, close(ChatClose.UserLeft)) }) { _, theirs, _ ->
            assertSame(ChatClose.UserLeft, assertIs<PeerSaid.Known<ChatClose>>(theirs.closedWith<ChatClose>()).code)
        }

    @Test
    fun aNumberTheReceiverHasNoNameForIsTheNumber() =
        ends(Closer.Client, { close(QuicAppErrorCode(77)) }) { _, theirs, _ ->
            assertEquals(77L, assertIs<PeerSaid.Unknown>(theirs.closedWith<ChatClose>()).wire)
        }

    @Test
    fun aQuicTransportErrorIsNoCloseOfThePeersApp() =
        // The library's own close sends QUIC's NO_ERROR (0), a code of the stack whatever number the app's enum has.
        ends(Closer.Client, {
            closeAs(
                com.ditchoom.transport.Shutdown
                    .Graceful(),
                com.ditchoom.sansio.CloseAsker.Library,
                com.ditchoom.sansio.UnfinishedWhy.Immediate,
            ).let {
            }
        }) { _, theirs, _ ->
            assertSame(PeerSaid.NoClose, theirs.closedWith<ChatClose>())
        }

    @Test
    fun aTextAtTheLimitArrivesWholeBesideTheCode() {
        val text = "t".repeat(QuicCloseText.MOST_BYTES)
        ends(Closer.Client, { close(ChatClose.UserLeft, said(text)) }) { _, theirs, raw ->
            assertSame(ChatClose.UserLeft, assertIs<PeerSaid.Known<ChatClose>>(theirs.closedWith<ChatClose>()).code)
            assertEquals(text, assertIs<QuicConnectionEnd.Closed.ByPeer.App>(raw).reason)
        }
    }

    @Test
    fun aTextMadeFromBytesInABufferArrivesAsTheBytesSaidIt() {
        val buffer = BufferFactory.Default.allocate(8.bytes)
        buffer.writeByte(0xE2.toByte())
        buffer.writeByte(0x82.toByte())
        buffer.writeByte(0xAC.toByte())
        buffer.resetForRead()
        val text = QuicCloseText.of(buffer).getOrElse { error("refused: $it") }
        ends(Closer.Server, { close(ChatClose.TooManyMessages, text) }) { _, _, raw ->
            assertEquals("\u20ac", assertIs<QuicConnectionEnd.Closed.ByPeer.App>(raw).reason)
        }
    }

    @Test
    fun anAbortSaysTheCodeAndTheText() =
        ends(Closer.Client, { abort(ChatClose.UserLeft, said("bye")) }) { _, theirs, raw ->
            assertSame(ChatClose.UserLeft, assertIs<PeerSaid.Known<ChatClose>>(theirs.closedWith<ChatClose>()).code)
            assertEquals("bye", assertIs<QuicConnectionEnd.Closed.ByPeer.App>(raw).reason)
        }

    @Test
    fun aCodeOutsideTheVarintIsRefusedBeforeAnythingIsSentAndTheConnectionStaysOpen() =
        ends(
            Closer.Client,
            {
                assertFailsWith<CodeOutOfRange> { close(ChatClose.Beyond) }
                assertFailsWith<CodeOutOfRange> { abort(ChatClose.Beyond) }
                assertFailsWith<CodeOutOfRange> { close(ChatClose.Beyond, said("x")) }
                close(ChatClose.UserLeft).let { }
            },
        ) { _, theirs, _ ->
            assertSame(ChatClose.UserLeft, assertIs<PeerSaid.Known<ChatClose>>(theirs.closedWith<ChatClose>()).code)
        }

    @Test
    fun aPeersLongOrRepairedTextIsBoundedForTheLogAndNeverDecidedOn() {
        // What quiche read of an ill-formed or over-long phrase is a String (repaired, never an error); the end keeps at most 256 characters of it.
        val reason = "\uFFFD" + "x".repeat(2_000)
        val end =
            QuicConnectionEnd.Closed.ByPeer
                .App(QuicAppErrorCode(2), reason)
                .asEnd()
        val peer = assertIs<End.PeerClosed>(end)
        assertEquals(PeerReason.MAX_CHARS, assertIs<PeerReason.Text>(peer.reason).text.length)
        assertSame(ChatClose.TooManyMessages, assertIs<PeerSaid.Known<ChatClose>>(end.closedWith<ChatClose>()).code)
    }
}
