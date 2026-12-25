package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.use
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.End
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicPeerLeaf
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.ServerEarlyData
import com.ditchoom.quic.StreamReceive
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.HandshakeHold
import com.ditchoom.quic.quiche.HandshakeHoldApi
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.demux.loopbackV4
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.session.QuicEarlyDataOutcome
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * What a server's handler is given before its client's handshake completes. Each test resumes with 0-RTT while
 * [HandshakeHoldApi] drops the client's Handshake packets at the server, so the server's handshake stays incomplete for
 * as long as the test holds it: datagrams that travelled as 0-RTT wait for it, a server hands a connection over at 0-RTT
 * with the leaf its client presented, and an early stream of a handshake that never completed is never handed out.
 */
class CoreEarlyEdgeTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    private val clientOptions =
        QuicOptions.Default
            .withApplicationProtocols(listOf(PROTOCOL))
            .withPeerVerification(PeerVerification.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withMigration(MigrationPolicy.Manual)
            .withDatagrams(DatagramSupport.Enabled())

    private val serverOptions = clientOptions.withEarlyData(ServerEarlyData.Accepted)

    /** What a handler saw of one datagram: its bytes, and whether the client's Finished was held as it arrived. */
    private data class SeenDatagram(
        val payload: String,
        val heldAtArrival: Boolean,
        val state: ConnectionPhase,
    )

    @Test
    fun aDatagramSentAs0RttReachesASingleReceiveOnlyOnceTheHandshakeCompleted() =
        recordedBlocking {
            earlyDatagramWaitsForTheHandshake { hold ->
                when (val received = coreDatagrams.receiveDatagram()) {
                    is SingleDatagramReceive.Received -> SeenDatagram(textOf(received.buffer), hold.holding, state.value)
                    is SingleDatagramReceive.Closed, SingleDatagramReceive.Overlapped -> null
                }
            }
        }

    /** A client sends a datagram as 0-RTT; a handler receiving it with [receive] gets it only after the handshake completed. */
    private suspend fun CoroutineScope.earlyDatagramWaitsForTheHandshake(receive: suspend CoreConnection.(HandshakeHold) -> SeenDatagram?) =
        withTimeout(60.seconds) {
            withHeldServer(serverOptions) { server, hold ->
                val seen = Channel<SeenDatagram>(Channel.UNLIMITED)
                val serving =
                    serve(server) {
                        receive(hold)?.let { seen.send(it) }
                        awaitCancellation()
                    }
                try {
                    val ticket = firstConnection(server.port, serving)
                    hold.holdHandshakes()
                    val sender = EarlyDatagramApi(platformQuicheApi(), EARLY_PAYLOAD)
                    val client = earlyConnect(server.port, ticket, sender) { }
                    try {
                        assertEquals(1, sender.sent(), "the datagram was queued with 0-RTT keys")
                        withTimeout(STEP) { hold.awaitFirstDrop() }
                        assertNull(
                            withTimeoutOrNull(HELD) { seen.receive() },
                            "a 0-RTT datagram was delivered before the handshake completed",
                        )
                        hold.release()
                        val late = withTimeout(STEP) { seen.receive() }
                        assertEquals(EARLY_PAYLOAD, late.payload)
                        assertTrue(!late.heldAtArrival, "delivered only once the client's Finished was let through. Saw $late")
                        assertIs<ConnectionPhase.Established>(late.state, "delivered once the handshake completed. Saw $late")
                    } finally {
                        client.connection.close(QuicError.NoError)
                    }
                } finally {
                    serving.cancel()
                }
            }
        }

    @Test
    fun aServerThatVerifiesItsClientsHandsAResumedConnectionOverAt0RttWithTheLeafItsClientPresented() =
        recordedBlocking {
            withTimeout(60.seconds) {
                mint().use { certificate ->
                    certificate.withPemFiles { clientTls ->
                        val trusting = { api: QuicheApi -> TrustingApi(api, clientTls.certChainPath) }
                        withHeldServer(serverOptions.withPeerVerification(PeerVerification.Required), trusting) { server, hold ->
                            val started = Channel<Pair<ConnectionPhase, QuicPeerLeaf>>(Channel.UNLIMITED)
                            val serving =
                                serve(server) {
                                    started.send(state.value to settledPublic().handshake.peerLeaf)
                                    awaitCancellation()
                                }
                            try {
                                val presenting = PresentingApi(platformQuicheApi(), clientTls)
                                // The client stays open until its server's handler saw it, so the handler reads it Established.
                                val (ticket, handedOver) = openedUntil(server.port, presenting) { withTimeout(STEP) { started.receive() } }
                                val (fullState, fullLeaf) = handedOver
                                assertIs<ConnectionPhase.Established>(fullState)
                                val full = assertIs<QuicPeerLeaf.Presented>(fullLeaf, "a full handshake reads the client's leaf")
                                assertEquals(certificate.hash, full.sha256)
                                hold.holdHandshakes()
                                val client = earlyConnect(server.port, ticket, presenting) { openEarlyStream() }
                                try {
                                    assertEquals(
                                        QuicResumptionOutcome.Resumed(QuicEarlyDataOutcome.Accepted),
                                        client.connection.resumption,
                                        "0-RTT must be accepted",
                                    )
                                    val (state, leaf) = withTimeout(STEP) { started.receive() }
                                    assertEquals(ConnectionPhase.Handshaking, state, "handed over at 0-RTT")
                                    assertTrue(hold.holding)
                                    val early = assertIs<QuicPeerLeaf.Presented>(leaf, "the resumed session carries the client's leaf")
                                    assertEquals(full.sha256, early.sha256, "the same leaf as the full handshake read")
                                    hold.release()
                                } finally {
                                    client.connection.close(QuicError.NoError)
                                }
                            } finally {
                                serving.cancel()
                            }
                        }
                    }
                }
            }
        }

    @Test
    fun aServerWithDefaultOptionsHandsAConnectionOverAt0RttWhenItsClientPresentsNoCertificate() =
        recordedBlocking {
            withTimeout(60.seconds) {
                val defaults = QuicOptions.Default.withApplicationProtocols(listOf(PROTOCOL)).withEarlyData(ServerEarlyData.Accepted)
                withHeldServer(defaults) { server, hold ->
                    val started = Channel<Pair<ConnectionPhase, QuicPeerLeaf>>(Channel.UNLIMITED)
                    val serving =
                        serve(server) {
                            started.send(state.value to settledPublic().handshake.peerLeaf)
                            awaitCancellation()
                        }
                    try {
                        val ticket = firstConnection(server.port, serving)
                        withTimeout(STEP) { started.receive() }
                        hold.holdHandshakes()
                        val client = earlyConnect(server.port, ticket, platformQuicheApi()) { openEarlyStream() }
                        try {
                            val (state, leaf) = withTimeout(STEP) { started.receive() }
                            assertEquals(ConnectionPhase.Handshaking, state, "handed over at 0-RTT")
                            assertTrue(hold.holding)
                            assertIs<QuicPeerLeaf.NotPresented>(leaf, "the client presented no certificate")
                            hold.release()
                        } finally {
                            client.connection.close(QuicError.NoError)
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    @Test
    fun anEarlyStreamOfAHandshakeThatNeverCompletedTakesNoReceiver() =
        recordedBlocking {
            withTimeout(60.seconds) {
                withHeldServer(
                    serverOptions.withIdleTimeout((IdleTimeout.After.of(SHORT_IDLE) as IdleTimeout.After.Made.Ok).timeout),
                ) { server, hold ->
                    // Each stream with the end of its own connection.
                    val streams = Channel<Pair<QuicIncomingStream, CompletableDeferred<Unit>>>(Channel.UNLIMITED)
                    val serving =
                        serve(server) {
                            val public = settledPublic()
                            val ended = CompletableDeferred<Unit>()
                            coroutineScope {
                                val handling =
                                    launch {
                                        public.handleStreams {
                                            streams.send(this to ended)
                                            awaitCancellation()
                                        }
                                    }
                                edge.closed.await()
                                ended.complete(Unit)
                                handling.cancel()
                            }
                        }
                    try {
                        val ticket = firstConnection(server.port, serving)
                        hold.holdHandshakes()
                        val client = earlyConnect(server.port, ticket, platformQuicheApi()) { openEarlyStream() }
                        try {
                            val (incoming, ended) = withTimeout(STEP) { streams.receive() }
                            val (_, receive) = assertIs<QuicStream>(incoming)
                            withTimeout(STEP) { ended.await() }
                            val taken = receive.receive(NothingReceived)
                            val notTaken = assertIs<StreamReceive.NotReceiving.Ended>(taken, "a receiver of it is told the end")
                            assertIs<com.ditchoom.outcome.End.Lost>(notTaken.end)
                            val read =
                                receive.seam.read(Deadline.Within(STEP)) { it.remaining() }.fold(
                                    { throw AssertionError("an early stream of a failed handshake was read") },
                                    { it },
                                )
                            assertIs<ScopedRead.End.ConnectionEnded>(read, "a read of it ends with the connection, as a receive does")
                        } finally {
                            client.connection.close(QuicError.NoError)
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    // ---- harness --------------------------------------------------------------------------------

    /** A receiver for a stream that must take none. */
    private object NothingReceived : QuicStreamReceiver {
        override fun onBytes(bytes: ReadBuffer) = throw AssertionError("an early stream of a failed handshake was read")

        override fun onEnd(end: End) = Unit
    }

    /** A core server whose quiche drops inbound Handshake datagrams while [HandshakeHold.holding]. */
    private suspend fun withHeldServer(
        options: QuicOptions,
        wrap: (QuicheApi) -> QuicheApi = { it },
        block: suspend CoroutineScope.(CoreServer, HandshakeHold) -> Unit,
    ) {
        val api = HandshakeHoldApi(wrap(platformQuicheApi()))
        val server =
            coreServe(
                mismatch = MismatchResponse.Fail,
                bind = loopbackV4(),
                tls = platformTlsConfig(),
                options = options,
                factory = leakedMemory(),
                api = api,
                readPolicy = Deadline.Within(STEP),
                writePolicy = Deadline.Within(STEP),
                stack = testNetStack,
                config = ServerConfig(clocks = realClock.clocks),
                clock = realClock,
            )
        try {
            coroutineScope { block(server, api) }
        } finally {
            server.close()
        }
    }

    /** The handlers of a server's connections, and the word that one of them has its connection. */
    private class Serving(
        private val job: Job,
        private val taken: Channel<Unit>,
    ) {
        /** Waits until a handler has the next connection the server handed over. */
        suspend fun tookOne() = withTimeout(STEP) { taken.receive() }

        fun cancel() = job.cancel()
    }

    /** Runs [handler] for every connection [server] hands over, each on its own, closing it once the handler is done or cancelled. */
    private fun CoroutineScope.serve(
        server: CoreServer,
        handler: suspend CoreConnection.() -> Unit,
    ): Serving {
        val taken = Channel<Unit>(Channel.UNLIMITED)
        val job =
            launch {
                val serving = this
                server.eachConnection { connection ->
                    taken.trySend(Unit)
                    serving.launch {
                        try {
                            connection.handler()
                        } catch (ended: Exception) {
                            // The test asserts on what its handler saw.
                        } finally {
                            // Nobody reads this connection again: what it held for readers when it ended goes back to the pool (closeNow keeps it).
                            connection.abandon(QuicError.NoError)
                        }
                    }
                }
            }
        return Serving(job, taken)
    }

    /**
     * A full handshake that takes its server's ticket. Its client stays until a handler of [serving] has the connection: one that ended with
     * nothing to read leaves the server's accept queue, and no handler ever hears of it.
     */
    private suspend fun firstConnection(
        port: Int,
        serving: Serving,
    ): QuicSessionTicket = openedUntil(port, platformQuicheApi()) { serving.tookOne() }.first

    /** A full handshake through [api] that takes its server's ticket and answers [whileOpen]'s value, run before the client closes. */
    private suspend fun <T> openedUntil(
        port: Int,
        api: QuicheApi,
        whileOpen: suspend () -> T,
    ): Pair<QuicSessionTicket, T> {
        val client = connectCore(realClock, port, loops = loops, api = api, options = clientOptions)
        try {
            val issued = withTimeout(STEP) { client.connection.sessionTicket.first { it is QuicSessionTicketState.Issued } }
            return assertIs<QuicSessionTicketState.Issued>(issued).ticket to whileOpen()
        } finally {
            client.connection.close(QuicError.NoError)
        }
    }

    /** Resumes with [ticket] through [api], running [early] as the 0-RTT block. */
    private suspend fun earlyConnect(
        port: Int,
        ticket: QuicSessionTicket,
        api: QuicheApi,
        early: suspend com.ditchoom.quic.session.QuicEarlyDataScope.() -> Unit,
    ): CoreClient =
        connectCore(
            realClock,
            port,
            loops = loops,
            api = api,
            options = clientOptions.withResumption(QuicResumption.ResumeWithEarlyData(ticket, early)),
        )

    private suspend fun com.ditchoom.quic.session.QuicEarlyDataScope.openEarlyStream() {
        val (send, _) = open().orFail()
        send.sendAndFinish(text(EARLY_PAYLOAD), STEP)
    }

    private fun text(payload: String): ReadBuffer {
        val out = BufferFactory.deterministic().allocate(payload.length.bytes)
        out.writeText(payload)
        out.resetForRead()
        return out
    }

    private fun textOf(buffer: com.ditchoom.buffer.PlatformBuffer): String {
        val text = buffer.readText(buffer.remaining())
        buffer.freeNativeMemory()
        return text
    }

    private companion object {
        val PROTOCOL = ApplicationProtocol("early-edge-test")
        const val EARLY_PAYLOAD = "early-hello"
        val STEP: Duration = 20.seconds

        /** How long nothing is expected while the handshake is held: many loopback round trips. */
        val HELD: Duration = 2.seconds

        /** The idle timeout that ends a held handshake. */
        val SHORT_IDLE: Duration = 2.seconds
    }
}

/** A client's quiche that presents the certificate of [tls]: every config it makes loads its chain and key. */
internal class PresentingApi(
    private val inner: QuicheApi,
    private val tls: QuicTlsConfig,
) : QuicheApi by inner {
    override fun configNew(version: Int): QuicheConfig =
        inner.configNew(version).also { config ->
            assertEquals(0, withPath(tls.certChainPath) { inner.configLoadCertChainFromPemFile(config, it) }, "the client's chain loads")
            assertEquals(0, withPath(tls.privKeyPath) { inner.configLoadPrivKeyFromPemFile(config, it) }, "the client's key loads")
        }
}

/** A server's quiche that verifies its clients against the certificate at [anchor]: every config it makes trusts it. */
internal class TrustingApi(
    private val inner: QuicheApi,
    private val anchor: String,
) : QuicheApi by inner {
    override fun configNew(version: Int): QuicheConfig =
        inner.configNew(version).also { config ->
            assertEquals(0, withPath(anchor) { inner.configLoadVerifyLocationsFromFile(config, it) }, "the client's certificate is trusted")
        }
}

/** Runs [load] with [path] as a C string in native memory. */
private fun withPath(
    path: String,
    load: (Long) -> Int,
): Int = nullTerminated(path, BufferPool.io).use { load(addressOf(it)) }

/**
 * A client's quiche that queues one datagram of [payload] as soon as it holds 0-RTT keys, from inside the loop's own
 * send, so it leaves in a 0-RTT packet of the first flight.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class EarlyDatagramApi(
    private val inner: QuicheApi,
    private val payload: String,
) : QuicheApi by inner {
    private val queued = AtomicInt(0)

    /** How many datagrams were queued with 0-RTT keys. */
    fun sent(): Int = queued.load()

    override fun connSend(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        sendInfo: QuicheSendInfo,
    ): Int {
        val written = inner.connSend(conn, buf, bufLen, sendInfo)
        if (queued.load() == 0 && inner.connIsInEarlyData(conn)) queue(conn)
        return written
    }

    private fun queue(conn: QuicheConn) {
        val buffer = BufferPool.io.allocate(payload.length.bytes)
        buffer.writeText(payload)
        when (val memory = NativeBytes.of(buffer)) {
            is Addressed.Native -> if (inner.connDgramSend(conn, memory.bytes.address, payload.length) == payload.length) queued.store(1)
            is Addressed.NotAddressable -> Unit
        }
        buffer.freeNativeMemory()
    }
}
