package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamClosedException
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A session's end stops a stream only after the stream was found empty (`stopAfterLooking`): what quiche holds for it (bytes
 * and the FIN) is read by the read that is out or comes next, and a read parked on a stream that holds nothing is stopped.
 */
class CoreStopAfterLookingVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    @Test
    fun aStreamWhoseBytesAndFinQuicHoldsAnswersThemAfterTheStopWasAskedLooking() =
        VirtualPair.with(options) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val incoming = CompletableDeferred<QuicIncomingStream>()
            val release = CompletableDeferred<Unit>()
            launch {
                server.acceptEachStream {
                    incoming.complete(this)
                    release.await()
                }
            }
            var finished = false
            launch {
                val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                assertIs<StreamWrite.Written>(stream.send.seam.write(bytes(), SendEnd.Finish))
                finished = true
            }
            pair.runUntil { finished && incoming.isCompleted }
            pair.runFor(pair.oneWay * 4)
            val receive = receiveOf(incoming.await())
            // Nobody has read: quiche holds the bytes and the FIN. The end asks to stop, looking first.
            receive.seam.stopAfterLooking(QuicAppErrorCode(9))
            pair.runFor(pair.oneWay)
            val after = ArrayList<String>()
            var done = false
            launch {
                while (!done) {
                    receive.seam.read { it.remaining() }.fold({ after += "data $it" }, {
                        after += it.toString()
                        done = true
                    })
                }
            }
            pair.runUntil { done }
            release.complete(Unit)
            closeBoth(pair, client, server)
            assertEquals(listOf("data $PAYLOAD", ScopedRead.End.PeerFinished.toString()), after)
        }

    @Test
    fun aStreamWhoseBytesAndFinAReadAlreadyTookStillAnswersItsEndAfterTheStopWasAskedLooking() =
        VirtualPair.with(options) { pair ->
            // The read that took the bytes took the FIN with them (quiche's recv answers both); nobody has read the end yet.
            assertEquals(listOf("data $PAYLOAD", END_FINISHED), afterTheStopWasAsked(pair, Peer.FinishedWithTheBytes))
        }

    @Test
    fun aStreamWhoseFinCameAfterTheBytesWereReadAndTheStopWasAskedAnswersItsEnd() =
        VirtualPair.with(options) { pair ->
            assertEquals(listOf("data $PAYLOAD", END_FINISHED), afterTheStopWasAsked(pair, Peer.FinishedAfterTheBytes))
        }

    @Test
    fun aStreamTheOtherSideResetAfterTheBytesAnswersTheResetAfterTheStopWasAsked() =
        VirtualPair.with(options) { pair ->
            assertEquals(listOf("data $PAYLOAD", "PeerReset(${QuicAppErrorCode(5)})"), afterTheStopWasAsked(pair, Peer.ResetAfterTheBytes))
        }

    private enum class Peer { FinishedWithTheBytes, FinishedAfterTheBytes, ResetAfterTheBytes }

    /** The peer sends 600 bytes as [peer] says, the server side reads them once, the end asks to stop looking, and the reads after answer. */
    private suspend fun CoroutineScope.afterTheStopWasAsked(
        pair: VirtualPair,
        peer: Peer,
    ): List<String> {
        val server = pair.accept().public()
        val client = pair.client.connection.public()
        val incoming = CompletableDeferred<QuicIncomingStream>()
        val release = CompletableDeferred<Unit>()
        launch {
            server.acceptEachStream {
                incoming.complete(this)
                release.await()
            }
        }
        var sent = false
        val sender = CompletableDeferred<com.ditchoom.quic.QuicSendStream>()
        launch {
            val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
            val end = if (peer == Peer.FinishedWithTheBytes) SendEnd.Finish else SendEnd.More
            assertIs<StreamWrite.Written>(stream.send.seam.write(bytes(), end))
            sender.complete(stream.send)
            sent = true
        }
        pair.runUntil { sent && incoming.isCompleted }
        pair.runFor(pair.oneWay * 4)
        val receive = receiveOf(incoming.await())
        val got = ArrayList<String>()
        var first = false
        launch {
            receive.seam.read { got += "data ${it.remaining()}" }
            first = true
        }
        pair.runUntil { first }
        when (peer) {
            Peer.FinishedWithTheBytes -> Unit
            Peer.FinishedAfterTheBytes -> {
                val send = sender.await()
                launch {
                    assertIs<StreamWrite.Written>(
                        send.seam.write(BufferFactory.deterministic().allocate(0.bytes).apply { resetForRead() }, SendEnd.Finish),
                    )
                }
            }
            Peer.ResetAfterTheBytes -> sender.await().seam.reset(QuicAppErrorCode(5))
        }
        pair.runFor(pair.oneWay * 4)
        receive.seam.stopAfterLooking(QuicAppErrorCode(9))
        pair.runFor(pair.oneWay)
        var done = false
        launch {
            while (!done) {
                receive.seam.read { it.remaining() }.fold({ got += "data $it" }, {
                    got += it.toString()
                    done = true
                })
            }
        }
        pair.runUntil { done }
        release.complete(Unit)
        closeBoth(pair, client, server)
        return got
    }

    @Test
    fun aReadParkedOnAStreamThatHoldsNothingIsStoppedAndMeetsTheClose() =
        VirtualPair.with(options) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val incoming = CompletableDeferred<QuicIncomingStream>()
            val release = CompletableDeferred<Unit>()
            launch {
                server.acceptEachStream {
                    incoming.complete(this)
                    release.await()
                }
            }
            var opened = false
            launch {
                val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                assertIs<StreamWrite.Written>(stream.send.seam.write(bytes()))
                opened = true
            }
            pair.runUntil { opened && incoming.isCompleted }
            val receive = receiveOf(incoming.await())
            var first = 0
            launch { receive.seam.read { first = it.remaining() } }
            pair.runUntil { first > 0 }
            var failure: Throwable? = null
            launch { failure = runCatching { receive.seam.read { it.remaining() } }.exceptionOrNull() }
            pair.runFor(pair.oneWay * 4)
            assertEquals(null, failure, "the second read is parked: nothing more came")
            receive.seam.stopAfterLooking(QuicAppErrorCode(9))
            pair.runUntil { failure != null }
            assertIs<QuicStreamClosedException>(failure)
            release.complete(Unit)
            closeBoth(pair, client, server)
        }

    /** The client closes gracefully so the server's acceptEachStream returns and the test's coroutines end. */
    private suspend fun CoroutineScope.closeBoth(
        pair: VirtualPair,
        client: com.ditchoom.quic.QuicConnection,
        server: com.ditchoom.quic.QuicConnection,
    ) {
        var closed = false
        launch {
            client.close(Shutdown.Graceful())
            closed = true
        }
        pair.runUntil { closed && server.life() !is QuicConnectionLife.Open }
    }

    private fun receiveOf(incoming: QuicIncomingStream): QuicReceiveStream =
        when (incoming) {
            is QuicStream -> incoming.receive
            is QuicReceiveStream -> incoming
        }

    private fun bytes() =
        BufferFactory.deterministic().allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val PAYLOAD = 600
        val END_FINISHED = ScopedRead.End.PeerFinished.toString()
    }
}
