@file:OptIn(InternalIoApi::class, InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.ByteLink
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.writeAll
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicLinkedStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.read
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketKeys
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours

/**
 * How a link takes a stream: from the peer, with bytes that were there before the link, from 0-RTT once the handshake confirmed it, and
 * against the stream's owner, who may cut or stop it at every step of the taking.
 */
class LinkTakingVirtualTests {
    @Test
    fun aLinkFindsTheBytesThatCameBeforeIt() =
        VirtualPair.with(OPTIONS) { pair ->
            val server = pair.accept().public()
            var peer: QuicStream? = null
            val serving =
                launch {
                    server.acceptEachStream {
                        peer = this as QuicStream
                        awaitCancellation()
                    }
                }
            launch { opened(pair).send.sendAndFinish(text(HELLO), 1.hours) }
            pair.runUntil { peer != null }
            pair.runFor(pair.oneWay * 4)
            var got = ""
            launch { got = checkNotNull(peer).linkedText() }
            pair.runUntil { got.isNotEmpty() }
            assertEquals(HELLO, got)
            serving.cancel()
        }

    @Test
    fun aLinkTakesAStreamOf0RttOnceTheHandshakeConfirmedIt() {
        var ticket: QuicSessionTicket? = null
        VirtualPair.with(EARLY, tls = tls, serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            val issued = pair.client.connection.sessionTicket
            pair.runUntil { issued.value is QuicSessionTicketState.Issued }
            ticket = assertIs<QuicSessionTicketState.Issued>(issued.value).ticket
        }
        VirtualPair.with(EARLY, tls = tls, serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            pair.accept()
            val got = ArrayList<String>()
            val arrivals = ArrayList<Any>()
            val serving =
                launch {
                    val server = pair.server.accept().public()
                    server.acceptEachStream {
                        arrivals += (this as CoreBidiStream).receive.arrival
                        got += linkedText()
                    }
                }
            val resumption =
                QuicResumption.ResumeWithEarlyData(checkNotNull(ticket)) { open().orFail().send.sendAndFinish(text(HELLO), 1.hours) }
            val client = pair.reconnect(EARLY.withResumption(resumption))
            launch { client.connection.runEarlyData(resumption, client.offer) { client.connection.established() } }
            pair.runUntil { got.isNotEmpty() }
            assertEquals(listOf(HELLO), got)
            assertEquals("Early", arrivals.single().toString().substringAfterLast('.'), "the stream came in 0-RTT")
            serving.cancel()
        }
    }

    /** The owner lets the stream go when the link has its directions and before the connection seated it. */
    @Test
    fun aStreamCutBeforeItsLinkIsSeatedIsCut() =
        taking { stream, ends ->
            val linked = stream.receive.link()
            check(stream.send.takenByLink())
            stream.abandon(CODE)
            linked.run { link ->
                link.read(BufferFactory.deterministic().allocate(8.bytes), ends)
                link.writeAll(listOf(text(HELLO)), ends)
            }
        }

    /** As above, and the other direction is not free: the stream is its callers' again, and stays cut. */
    @Test
    fun aStreamCutWhileALinkThatIsRefusedTakesItIsCut() =
        taking { stream, ends ->
            val linked = stream.receive.link()
            stream.abandon(CODE)
            stream.receive.unlink(linked)
            assertEquals(PlainState.Done, stream.plainState())
            ends.heard += "stopped"
            ends.heard += "reset"
        }

    /** A caller's stop beside a link that never comes to be is not lost. */
    @Test
    fun aStreamStoppedWhileALinkThatIsRefusedTakesItIsStopped() =
        taking { stream, ends ->
            val linked = stream.receive.link()
            stream.receive.stop(CODE)
            stream.receive.unlink(linked)
            assertEquals(PlainState.Done, stream.receive.readState())
            stream.send.reset(CODE)
            ends.heard += "stopped"
            ends.heard += "reset"
        }

    /** A stop that came first is the stream's end: no link takes it after. */
    @Test
    fun aStoppedStreamIsRefusedToALink() =
        taking { stream, ends ->
            stream.receive.stop(CODE)
            try {
                stream.onLink { ends.heard += "linked" }
            } catch (refused: IllegalStateException) {
                ends.heard += "refused"
            }
            stream.send.reset(CODE)
            ends.heard += "reset"
        }

    /** [taker] leaves the client's stream ended: it hears of it twice, and the peer finds our side reset with [CODE]. */
    private fun taking(taker: suspend (CoreBidiStream, Heard) -> Unit) =
        VirtualPair.with(OPTIONS) { pair ->
            val server = pair.accept().public()
            var peerHeard: ScopedRead.NoData? = null
            val serving =
                launch {
                    server.acceptEachStream {
                        (this as QuicStream)
                            .receive.seam
                            .read { }
                            .fold({}, { why -> peerHeard = why })
                    }
                }
            val ends = Heard()
            launch { taker(opened(pair) as CoreBidiStream, ends) }
            pair.runUntil { ends.heard.size == 2 && peerHeard != null }
            assertEquals(CODE, assertIs<ScopedRead.End.PeerReset>(peerHeard).code)
            serving.cancel()
        }

    private suspend fun opened(pair: VirtualPair): QuicStream =

        pair.client.connection
            .public()
            .open()
            .getOrElse { throw AssertionError("no stream: $it") }

    private class Heard :
        LinkReads,
        LinkWrites {
        val heard = ArrayList<String>()

        override fun bytes(count: Int) = Unit

        override fun finished() {
            heard += "finished"
        }

        override fun written() {
            heard += "written"
        }

        override fun ended(end: End) {
            heard += end.toString()
        }
    }

    /** The stream's text to its end, read by a link. */
    private suspend fun Any.linkedText(): String = (this as QuicLinkedStream).onLink { it.textToEnd() }

    private suspend fun ByteLink.textToEnd(): String {
        val into = BufferFactory.deterministic().allocate(64.bytes)
        var going = true
        val told =
            object : LinkReads {
                override fun bytes(count: Int) = Unit

                override fun finished() {
                    going = false
                }

                override fun ended(end: End) {
                    going = false
                }
            }
        while (going) read(into, told)
        into.resetForRead()
        return into.readText(into.remaining()).also { into.freeNativeMemory() }
    }

    private companion object {
        const val HELLO = "hello"
        val CODE = QuicAppErrorCode(7L)
        val OPTIONS =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withPmtuDiscovery(PmtuDiscovery.Off)
                .withIncomingStreams(IncomingStreams.Accept())
        val EARLY = OPTIONS.withSessionStore(QuicSessionStore.NotKept)
        val tls = platformTlsConfig().withSessionTicketKeys(QuicSessionTicketKeys.Shared(keyMaterial()))

        fun text(payload: String): PlatformBuffer =
            BufferFactory.deterministic().allocate(payload.length.bytes).apply {
                writeText(payload)
                resetForRead()
            }

        private fun keyMaterial(): ReadBuffer {
            val key = BufferFactory.managed().allocate(QuicSessionTicketKeys.Shared.KEY_BYTES.bytes)
            repeat(QuicSessionTicketKeys.Shared.KEY_BYTES) { key.writeByte((it * 7 + 3).toByte()) }
            key.resetForRead()
            return key
        }
    }
}
