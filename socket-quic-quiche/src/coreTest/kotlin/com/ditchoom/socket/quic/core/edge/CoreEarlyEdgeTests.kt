package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.use
import com.ditchoom.socket.quic.DatagramOptions
import com.ditchoom.socket.quic.DatagramReceive
import com.ditchoom.socket.quic.HandshakeHold
import com.ditchoom.socket.quic.HandshakeHoldApi
import com.ditchoom.socket.quic.MigrationPolicy
import com.ditchoom.socket.quic.QuicConnectionState
import com.ditchoom.socket.quic.QuicEarlyDataOutcome
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicIncomingStream
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicPeerLeaf
import com.ditchoom.socket.quic.QuicResumption
import com.ditchoom.socket.quic.QuicResumptionOutcome
import com.ditchoom.socket.quic.QuicSessionTicket
import com.ditchoom.socket.quic.QuicSessionTicketState
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.QuicStreamReceiver
import com.ditchoom.socket.quic.QuicTlsConfig
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.QuicheConfig
import com.ditchoom.socket.quic.QuicheConn
import com.ditchoom.socket.quic.QuicheSendInfo
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.StreamReceive
import com.ditchoom.socket.quic.core.conn.MismatchResponse
import com.ditchoom.socket.quic.core.demux.loopbackV4
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.coreTest
import com.ditchoom.socket.quic.core.testing.platformQuicheApi
import com.ditchoom.socket.quic.core.testing.platformTlsConfig
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.core.udp.Addressed
import com.ditchoom.socket.quic.core.udp.NativeBytes
import com.ditchoom.socket.quic.forEach
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.quic.read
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

/**
 * What a server's handler is given before its client's handshake completes. Each test resumes with 0-RTT while
 * [HandshakeHoldApi] drops the client's Handshake packets at the server, so the server's handshake stays incomplete for
 * as long as the test holds it: datagrams that travelled as 0-RTT wait for it, a server hands a connection over at 0-RTT
 * with the leaf its client presented, and an early stream of a handshake that never completed is never handed out.
 */
class CoreEarlyEdgeTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    private val clientOptions =
        QuicOptions(
            alpnProtocols = listOf(PROTOCOL),
            verifyPeer = false,
            idleTimeout = 10.seconds,
            migration = MigrationPolicy.Manual,
            datagrams = DatagramOptions(),
        )

    private val serverOptions = clientOptions.copy(enableEarlyData = true)

    /** What a handler saw of one datagram: its bytes, and whether the client's Finished was held as it arrived. */
    private data class SeenDatagram(
        val payload: String,
        val heldAtArrival: Boolean,
        val state: QuicConnectionState,
    )

    @Test
    fun aDatagramSentAs0RttReachesASingleReceiveOnlyOnceTheHandshakeCompleted() =
        coreTest("CoreEarlyEdgeTests.aDatagramSentAs0RttReachesASingleReceiveOnlyOnceTheHandshakeCompleted") {
            earlyDatagramWaitsForTheHandshake { hold ->
                when (val received = coreDatagrams.receiveDatagram()) {
                    is SingleDatagramReceive.Received -> SeenDatagram(textOf(received.buffer), hold.holding, state.value)
                    is SingleDatagramReceive.NotReceived -> null
                }
            }
        }

    @Test
    fun aDatagramSentAs0RttReachesABatchReceiveOnlyOnceTheHandshakeCompleted() =
        coreTest("CoreEarlyEdgeTests.aDatagramSentAs0RttReachesABatchReceiveOnlyOnceTheHandshakeCompleted") {
            earlyDatagramWaitsForTheHandshake { hold ->
                val received =
                    coreDatagrams.receive { batch ->
                        val payload = StringBuilder()
                        batch.forEach { payload.append(it.readString(it.remaining(), Charset.UTF8)) }
                        SeenDatagram(payload.toString(), hold.holding, state.value)
                    }
                when (received) {
                    is DatagramReceive.Batch -> received.value
                    is DatagramReceive.NotReceived -> null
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
                    val ticket = firstConnection(server.port)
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
                        assertIs<QuicConnectionState.Established>(late.state, "delivered once the handshake completed. Saw $late")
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
        coreTest("CoreEarlyEdgeTests.aServerThatVerifiesItsClientsHandsAResumedConnectionOverAt0RttWithTheLeafItsClientPresented") {
            withTimeout(60.seconds) {
                mint().use { certificate ->
                    certificate.withPemFiles { clientTls ->
                        val trusting = { api: QuicheApi -> TrustingApi(api, clientTls.certChainPath) }
                        withHeldServer(serverOptions.copy(verifyPeer = true), trusting) { server, hold ->
                            val started = Channel<Pair<QuicConnectionState, QuicPeerLeaf>>(Channel.UNLIMITED)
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
                                assertIs<QuicConnectionState.Established>(fullState)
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
                                    assertEquals(QuicConnectionState.Handshaking, state, "handed over at 0-RTT")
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
        coreTest("CoreEarlyEdgeTests.aServerWithDefaultOptionsHandsAConnectionOverAt0RttWhenItsClientPresentsNoCertificate") {
            withTimeout(60.seconds) {
                val defaults = QuicOptions(alpnProtocols = listOf(PROTOCOL), enableEarlyData = true)
                withHeldServer(defaults) { server, hold ->
                    val started = Channel<Pair<QuicConnectionState, QuicPeerLeaf>>(Channel.UNLIMITED)
                    val serving =
                        serve(server) {
                            started.send(state.value to settledPublic().handshake.peerLeaf)
                            awaitCancellation()
                        }
                    try {
                        val ticket = firstConnection(server.port)
                        withTimeout(STEP) { started.receive() }
                        hold.holdHandshakes()
                        val client = earlyConnect(server.port, ticket, platformQuicheApi()) { openEarlyStream() }
                        try {
                            val (state, leaf) = withTimeout(STEP) { started.receive() }
                            assertEquals(QuicConnectionState.Handshaking, state, "handed over at 0-RTT")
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
        coreTest("CoreEarlyEdgeTests.anEarlyStreamOfAHandshakeThatNeverCompletedTakesNoReceiver") {
            withTimeout(60.seconds) {
                withHeldServer(serverOptions.copy(idleTimeout = SHORT_IDLE)) { server, hold ->
                    // Each stream with the end of its own connection.
                    val streams = Channel<Pair<QuicIncomingStream, CompletableDeferred<Unit>>>(Channel.UNLIMITED)
                    val serving =
                        serve(server) {
                            val public = settledPublic()
                            val ended = CompletableDeferred<Unit>()
                            coroutineScope {
                                val handling =
                                    launch {
                                        public.handleStreams { incoming ->
                                            streams.send(incoming to ended)
                                            awaitCancellation()
                                        }
                                    }
                                edge.closed.await()
                                ended.complete(Unit)
                                handling.cancel()
                            }
                        }
                    try {
                        val ticket = firstConnection(server.port)
                        hold.holdHandshakes()
                        val client = earlyConnect(server.port, ticket, platformQuicheApi()) { openEarlyStream() }
                        try {
                            val (incoming, ended) = withTimeout(STEP) { streams.receive() }
                            val (_, receive) = assertIs<QuicStream>(incoming)
                            withTimeout(STEP) { ended.await() }
                            val taken = receive.receive(NothingReceived)
                            val notTaken = assertIs<StreamReceive.NotReceiving.Ended>(taken, "a receiver of it is told the end")
                            assertIs<ScopedRead.End.ConnectionEnded>(notTaken.end)
                            val read =
                                receive.read(ReadPolicy.Bounded(STEP)) { it.remaining() }.fold(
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

        override fun onEnd(end: ScopedRead.End) = Unit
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
                factory = BufferFactory.network(),
                api = api,
                readPolicy = ReadPolicy.Bounded(STEP),
                writePolicy = WritePolicy.Bounded(STEP),
                stack = testNetStack,
            )
        try {
            coroutineScope { block(server, api) }
        } finally {
            server.close()
        }
    }

    /** Runs [handler] for every connection [server] hands over, each on its own, closing it once the handler is done or cancelled. */
    private fun CoroutineScope.serve(
        server: CoreServer,
        handler: suspend CoreConnection.() -> Unit,
    ): Job =
        launch {
            val serving = this
            server.connections().collect { connection ->
                serving.launch {
                    try {
                        connection.handler()
                    } catch (ended: Exception) {
                        // The test asserts on what its handler saw.
                    } finally {
                        connection.closeNow(QuicError.NoError)
                    }
                }
            }
        }

    private suspend fun firstConnection(
        port: Int,
        api: QuicheApi = platformQuicheApi(),
    ): QuicSessionTicket = openedUntil(port, api) { }.first

    /** A full handshake through [api] that takes its server's ticket and answers [whileOpen]'s value, run before the client closes. */
    private suspend fun <T> openedUntil(
        port: Int,
        api: QuicheApi,
        whileOpen: suspend () -> T,
    ): Pair<QuicSessionTicket, T> {
        val client = connectCore(port, loops = loops, api = api, options = clientOptions)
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
        early: suspend com.ditchoom.socket.quic.QuicEarlyDataScope.() -> Unit,
    ): CoreClient =
        connectCore(
            port,
            loops = loops,
            api = api,
            options = clientOptions.copy(resumption = QuicResumption.ResumeWithEarlyData(ticket, early)),
        )

    private suspend fun com.ditchoom.socket.quic.QuicEarlyDataScope.openEarlyStream() {
        val (send, _) = openStream().orFail()
        send.sendAndFinish(text(EARLY_PAYLOAD), STEP)
    }

    private fun text(payload: String): ReadBuffer {
        val out = BufferFactory.deterministic().allocate(payload.length)
        out.writeString(payload, Charset.UTF8)
        out.resetForRead()
        return out
    }

    private fun textOf(buffer: com.ditchoom.buffer.PlatformBuffer): String {
        val text = buffer.readString(buffer.remaining(), Charset.UTF8)
        buffer.freeNativeMemory()
        return text
    }

    private companion object {
        const val PROTOCOL = "early-edge-test"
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
): Int = nullTerminated(path, BufferFactory.network()).use { load(addressOf(it)) }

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
        val buffer = BufferFactory.network().allocate(payload.length)
        buffer.writeString(payload, Charset.UTF8)
        when (val memory = NativeBytes.of(buffer)) {
            is Addressed.Native -> if (inner.connDgramSend(conn, memory.bytes.address, payload.length) == payload.length) queued.store(1)
            is Addressed.NotAddressable -> Unit
        }
        buffer.freeNativeMemory()
    }
}
