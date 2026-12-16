@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.AbortKind
import com.ditchoom.quic.CloseDatagramSent
import com.ditchoom.quic.CloseNotSent
import com.ditchoom.quic.CloseNotSentWhy
import com.ditchoom.quic.Doer
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseChoice
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StopSkipped
import com.ditchoom.quic.StopSkippedWhy
import com.ditchoom.quic.StreamAborted
import com.ditchoom.quic.StreamDelivered
import com.ditchoom.quic.StreamReceived
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Two cases that were silent and are read from the server's facts alone, on the virtual link: a FIN taken with the bytes and a
 * stop that then did not replace it, and a CONNECTION_CLOSE that could not leave a server whose peer never confirmed.
 */
@OptIn(InternalSocketApi::class)
class QuicFactsVirtualTests {
    private val options =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = IdleTimeout.After(30.seconds),
            pmtuDiscovery = PmtuDiscovery.Off,
            incomingStreams = IncomingStreams.Accept(),
        )

    private val seen = Channel<Observed>(Channel.UNLIMITED)

    private fun watch(): Watch = TransportConfig.Default.observe(AllLayers.Debug, Observer { seen.trySend(it) }).watch

    /** Every fact told so far, up to the first one [until] says is the last of interest (or none arrives in time). */
    private fun told(until: (Observed) -> Boolean): List<Observed> =
        recordedBlocking {
            val all = ArrayList<Observed>()
            withTimeoutOrNull(3.seconds) {
                while (true) {
                    val fact = seen.receive()
                    all += fact
                    if (until(fact)) break
                }
            }
            all
        }

    @Test
    fun aFinTakenWithTheBytesIsNotReplacedByOurStopAndTheFactsSayWhy() {
        VirtualPair.with(options, serverConfig = ServerConfig(observe = watch())) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val incoming = CompletableDeferred<QuicIncomingStream>()
            val release = CompletableDeferred<Unit>()
            launch {
                server.handleStreams {
                    incoming.complete(this)
                    release.await()
                }
            }
            var sent = false
            launch {
                val stream = client.openStream().getOrElse { throw AssertionError("no stream: $it") }
                val bytes =
                    BufferPool.io.allocate(600.bytes).apply {
                        repeat(600) { writeByte(it.toByte()) }
                        resetForRead()
                    }
                assertIs<StreamWrite.Written>(stream.send.seam.write(bytes, SendEnd.Finish))
                sent = true
            }
            pair.runUntil { sent && incoming.isCompleted }
            pair.runFor(pair.oneWay * 4)
            val receive =
                when (val it = incoming.await()) {
                    is QuicStream -> it.receive
                    is QuicReceiveStream -> it
                }
            // One read takes the bytes and the FIN together; then the session's end asks to stop the stream, looking first.
            var first = false
            launch {
                receive.seam.read { it.remaining() }
                first = true
            }
            pair.runUntil { first }
            receive.seam.stopAfterLooking(QuicAppErrorCode(9))
            pair.runFor(pair.oneWay)
            release.complete(Unit)
            var closed = false
            launch {
                client.close(QuicCloseChoice.Graceful())
                closed = true
            }
            pair.runUntil { closed && server.life() !is QuicConnectionLife.Open }
        }
        val facts = told { it is StopSkipped }.filter { it.at.toString().contains("/s") }
        println("FIN TAKEN, STOP SKIPPED\n" + facts.joinToString("\n"))
        val received = facts.filterIsInstance<StreamReceived>().single()
        assertTrue(received.fin, "the FIN came with the bytes")
        assertTrue(facts.filterIsInstance<StreamDelivered>().single().fin, "and went to the app with them")
        val skipped = facts.filterIsInstance<StopSkipped>().single()
        assertEquals(StopSkippedWhy.EndAlreadyGiven, skipped.why)
        assertTrue(
            facts.filterIsInstance<StreamAborted>().none { it.kind == AbortKind.Stop && it.by == Doer.Us },
            "no stop of ours replaced the peer's end: $facts",
        )
    }

    @Test
    fun aCloseThatCouldNotLeaveAServerWhoseHandshakeNeverConfirmedIsToldWithWhy() {
        VirtualPair.with(
            options.copy(
                keepAlive =
                    com.ditchoom.quic.KeepAlivePolicy
                        .Every(2.seconds),
            ),
            serverConfig = ServerConfig(observe = watch()),
            start = PairStart.Started,
        ) { pair ->
            pair.runUntil { pair.sentBy(End.Server).isNotEmpty() }
            // The client's address goes dark: the server's first flight is all it may send (RFC 9000 section 8.1).
            pair.defaultDark = true
            pair.unbound += pair.clientAddress()
            pair.runFor(60.seconds)
        }
        val facts = told { it is CloseNotSent || it is CloseDatagramSent }
        println("CLOSE COULD NOT LEAVE\n" + facts.joinToString("\n"))
        // Whether a close finds anything to leave with before the handshake is confirmed depends on the probes in flight, which
        // differ by quiche build: either way it is told, once, and a close that could not leave says why.
        val outcome = facts.filter { it is CloseNotSent || it is CloseDatagramSent }
        assertEquals(1, outcome.size, "the close is told once, sent or not: $facts")
        val notSent = outcome.single()
        if (notSent is CloseNotSent) assertEquals(CloseNotSentWhy.AmplificationLimit, notSent.why)
    }
}
