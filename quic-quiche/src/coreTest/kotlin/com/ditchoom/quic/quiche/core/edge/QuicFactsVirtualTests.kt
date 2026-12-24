@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.Deadline
import com.ditchoom.quic.AbortKind
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.CloseAsked
import com.ditchoom.quic.CloseDatagramSent
import com.ditchoom.quic.CloseNotSent
import com.ditchoom.quic.CloseNotSentWhy
import com.ditchoom.quic.DatagramSent
import com.ditchoom.quic.Doer
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StopSkipped
import com.ditchoom.quic.StopSkippedWhy
import com.ditchoom.quic.StreamAborted
import com.ditchoom.quic.StreamDelivered
import com.ditchoom.quic.StreamEnd
import com.ditchoom.quic.StreamReceived
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.readTestText
import com.ditchoom.quic.quiche.core.testing.scratchDirectory
import com.ditchoom.quic.quiche.core.testing.writeTestText
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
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
        QuicOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withPeerVerification(PeerVerification.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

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
        VirtualPair.with(options, serverConfig = { ServerConfig(observe = watch(), clocks = it) }) { pair ->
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
                val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                val bytes =
                    BufferFactory.deterministic().allocate(600.bytes).apply {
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
                client.close(Shutdown.Graceful())
                closed = true
            }
            pair.runUntil { closed && server.life() !is QuicConnectionLife.Open }
        }
        val facts = told { it is StopSkipped }.filter { it.at.toString().contains("/s") }
        println("FIN TAKEN, STOP SKIPPED\n" + facts.joinToString("\n"))
        val received = facts.filterIsInstance<StreamReceived>().single()
        assertTrue(received.end == StreamEnd.Fin, "the FIN came with the bytes")
        assertTrue(facts.filterIsInstance<StreamDelivered>().single().end == StreamEnd.Fin, "and went to the app with them")
        val skipped = facts.filterIsInstance<StopSkipped>().single()
        assertEquals(StopSkippedWhy.EndAlreadyGiven, skipped.why)
        assertTrue(
            facts.filterIsInstance<StreamAborted>().none { it.kind == AbortKind.Stop && it.by == Doer.Us },
            "no stop of ours replaced the peer's end: $facts",
        )
    }

    /** A write cut short by its deadline resets its stream: the fact says a write was cut, not that the app asked for a reset. */
    @Test
    fun aWriteItsDeadlineCutIsToldAsCut() {
        VirtualPair.with(options, serverConfig = { ServerConfig(observe = watch(), clocks = it) }) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            var answered = false
            launch {
                server.handleStreams {
                    val send = (this as QuicStream).send
                    val more = BufferFactory.deterministic().allocate((4 * 1024 * 1024).bytes)
                    send.seam.write(more, SendEnd.Finish, Deadline.Within(1.seconds))
                    more.freeNativeMemory()
                    answered = true
                }
            }
            launch {
                val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                val hello = BufferFactory.deterministic().allocate(1.bytes)
                assertIs<StreamWrite.Written>(stream.send.seam.write(hello, SendEnd.Finish))
                hello.freeNativeMemory()
            }
            pair.runUntil { answered }
            pair.runFor(pair.oneWay * 2)
        }
        val cut = told { it is StreamAborted && it.kind == AbortKind.Reset }.filterIsInstance<StreamAborted>()
        assertEquals(listOf(AbortWhy.WriteCut), cut.map { it.why })
    }

    /** What one run of an unconfirmed server's close showed: the facts told, and what the link carried from the server around the ask. */
    private class CloseRun(
        val facts: List<Observed>,
        /** Server datagrams on the link when the run ended. */
        val wireTotal: Int,
    ) {
        val asked: Boolean get() = facts.any { it is CloseAsked }

        /**
         * What the link carried beyond the datagrams told before the ask. Counted in the facts' own order and not as the observer
         * hears of the ask: it hears on a thread of its own, after the link may already have carried the close.
         */
        val leftAfterTheAsk: Int get() = wireTotal - facts.takeWhile { it !is CloseAsked }.count { it is DatagramSent }
    }

    /**
     * A server whose first flight went out and whose client's address then went dark runs to its handshake deadline, where it asks
     * to close with the handshake never confirmed: the only datagrams the close could ride are the ones the link carried after the ask.
     */
    private fun unconfirmedServerClosing(tls: QuicTlsConfig = platformTlsConfig()): CloseRun {
        var wireTotal = 0
        VirtualPair.with(
            options.withKeepAlive((KeepAlivePolicy.Every.of(2.seconds) as KeepAlivePolicy.Every.Made.Ok).policy),
            tls = tls,
            serverConfig = { ServerConfig(observe = watch(), clocks = it) },
            start = PairStart.Started,
        ) { pair ->
            pair.runUntil { pair.sentBy(End.Server).isNotEmpty() }
            // The client's address goes dark: the server's first flight is all it may send (RFC 9000 section 8.1).
            pair.defaultDark = true
            pair.unbound += pair.clientAddress()
            pair.runFor(60.seconds)
            wireTotal = pair.sentBy(End.Server).size
        }
        val facts = told { it is CloseNotSent || it is CloseDatagramSent }
        println("CLOSE COULD NOT LEAVE (server datagrams on the link: $wireTotal)\n" + facts.joinToString("\n"))
        return CloseRun(facts, wireTotal)
    }

    @Test
    fun aCloseOfAServerWhoseHandshakeNeverConfirmedIsToldSentExactlyWhenADatagramLeftAfterTheAsk() {
        val run = unconfirmedServerClosing()
        assertTrue(run.asked, "the close was asked: ${run.facts}")
        val outcome = run.facts.filter { it is CloseNotSent || it is CloseDatagramSent }
        assertEquals(1, outcome.size, "the close is told once, sent or not: ${run.facts}")
        if (run.leftAfterTheAsk > 0) {
            assertIs<CloseDatagramSent>(outcome.single(), "the link carried ${run.leftAfterTheAsk} server datagram(s) after the ask")
        } else {
            val notSent = assertIs<CloseNotSent>(outcome.single(), "the link carried nothing from the server after the ask")
            assertEquals(CloseNotSentWhy.AmplificationLimit, notSent.why)
        }
        assertEquals(
            run.wireTotal,
            run.facts.count { it is DatagramSent },
            "every datagram the server's link carried was told as sent, and none else: ${run.facts}",
        )
    }

    @Test
    fun aCloseOfAServerWhoseFirstFlightSpentTheWholeCreditIsToldNotSentWithTheAmplificationLimit() {
        // The platform's own certificate repeated far past 3 x 1200 bytes: the first flight spends the whole credit the client's 1200 bytes gave.
        val own = platformTlsConfig()
        val chain = readTestText(own.certChainPath)
        val path = scratchDirectory("quic-facts-chain") + "/chain.crt"
        writeTestText(path, chain.repeat(40))
        val run = unconfirmedServerClosing(QuicTlsConfig.of(path, own.privKeyPath))
        assertTrue(run.asked, "the close was asked: ${run.facts}")
        assertEquals(0, run.leftAfterTheAsk, "nothing could leave once the credit was spent: ${run.facts}")
        val outcome = run.facts.filter { it is CloseNotSent || it is CloseDatagramSent }
        val notSent = assertIs<CloseNotSent>(outcome.single(), "told once, as not sent: ${run.facts}")
        assertEquals(CloseNotSentWhy.AmplificationLimit, notSent.why)
        assertTrue(
            run.facts.filterIsInstance<DatagramSent>().sumOf { it.size.inWholeBytes } >= 3 * 1200,
            "the credit was spent by what the server sent: ${run.facts}",
        )
    }
}
