package com.ditchoom.quic.quiche

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeBytes
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.forServer
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a probe timeout (PTO) re-sends, on a real quiche pair and a virtual clock, on each recovery implementation: BBRv2
 * runs on one, Reno and CUBIC on the other. Every acknowledgement is lost, so nothing but the probes can bring the data.
 *
 * The first is the interop run 48196453543 (xquic client, 30 % loss): two unacknowledged packets holding the session
 * ticket filled every probe the server sent, and the response behind them was never sent again.
 */
abstract class PtoProbeTestSuite {
    internal abstract fun simEnv(): MigrationSimEnv

    @Test
    fun aResponseIsReSentAheadOfTheTicketsBeforeIt() =
        eachRecovery { pair ->
            pair.ticketsThenResponseLost()
            pair.deliver(pair.serverPto(), pair.client)
            assertEquals(RESPONSE.length to true, pair.readAll(pair.client, REQUEST))
        }

    @Test
    fun eitherProbeAloneCarriesTheResponse() {
        for (arrives in 0..1) {
            eachRecovery { pair ->
                pair.ticketsThenResponseLost()
                val probes = pair.serverPto()
                assertEquals(2, probes.size, "a PTO with data to re-send sends two probes")
                pair.deliver(listOf(probes[arrives]), pair.client)
                assertEquals(RESPONSE.length to true, pair.readAll(pair.client, REQUEST), "probe $arrives")
            }
        }
    }

    @Test
    fun eitherProbeAloneCarriesTheLostTailAndItsFin() {
        for (arrives in 0..1) {
            eachRecovery { pair ->
                pair.connected()
                pair.streamSend(pair.client, REQUEST, "request", fin = true)
                pair.exchange(DEFAULT_PATH_LATENCY) { true }
                val long = RESPONSE.repeat(4)
                assertEquals(long.length, pair.streamSend(pair.server, REQUEST, long, fin = true))
                val response = pair.sends(pair.server)
                assertTrue(response.size > 2, "the response takes several datagrams")
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(response.dropLast(1), pair.client)
                val acknowledgements = pair.sends(pair.client)
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(acknowledgements, pair.server)
                pair.sends(pair.server)
                val probes = pair.serverPto()
                assertEquals(2, probes.size, "the tail's PTO sends two probes")
                pair.deliver(listOf(probes[arrives]), pair.client)
                assertEquals(long.length to true, pair.readAll(pair.client, REQUEST), "probe $arrives")
            }
        }
    }

    @Test
    fun everyRequestOfAClientIsReSentInTurn() =
        eachRecovery { pair ->
            pair.connected()
            assertEachStreamArrives(pair, from = pair.client, to = pair.server, streams = List(STREAMS) { QuicStreamId(it * 4L) })
        }

    @Test
    fun everyStreamOfAServerIsReSentInTurn() =
        eachRecovery { pair ->
            pair.connected()
            // Server-initiated unidirectional streams.
            assertEachStreamArrives(pair, from = pair.server, to = pair.client, streams = List(UNI_STREAMS) { QuicStreamId(it * 4L + 3) })
        }

    @Test
    fun handshakeDoneRidesBesideTheStreamData() {
        for (arrives in 0..1) {
            eachRecovery { pair ->
                // The client sends no 1-RTT packet, so no acknowledgement of one can confirm it (RFC 9001 §4.1.2).
                pair.handshakeUpToTheClientsFinished()
                val finished = pair.sends(pair.client)
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(finished, pair.server)
                pair.sends(pair.server)
                assertEquals(4, pair.streamSend(pair.server, QuicStreamId(3), "data", fin = true))
                pair.sends(pair.server)
                pair.deliver(listOf(pair.serverPto()[arrives]), pair.client)
                assertEquals(4 to true, pair.readAll(pair.client, QuicStreamId(3)), "probe $arrives")
                assertTrue(pair.confirmed(pair.client), "probe $arrives confirms the client")
            }
        }
    }

    @Test
    fun aResponseNeverAcknowledgedDoesNotKeepTheTicketOut() =
        eachRecovery { pair ->
            pair.ticketsThenResponseLost()
            repeat(SESSION_TURNS) {
                pair.deliver(pair.serverPto(), pair.client)
                pair.sends(pair.client)
            }
            val held = pair.onClock(pair.client) { simEnv().api.connSession(pair.client, 0L, 0) }
            assertTrue(held > 0, "the client has a ticket after $SESSION_TURNS PTOs; connSession answered $held")
        }

    @Test
    fun lostDatagramFramesDoNotTakeTheStreamsProbes() =
        eachRecovery(migrationSimOptions().withDatagrams(DatagramSupport.Enabled())) { pair ->
            pair.connected()
            repeat(4) {
                assertEquals(DATAGRAM, pair.datagramSend(pair.client, DATAGRAM))
                pair.sends(pair.client)
            }
            pair.streamSend(pair.client, REQUEST, "request", fin = true)
            pair.sends(pair.client)
            pair.deliver(pair.clientPto(), pair.server)
            assertEquals(7 to true, pair.readAll(pair.server, REQUEST))
        }

    @Test
    fun aClientsHandshakeProbesCarryEachRequestInTurn() =
        eachRecovery { pair ->
            pair.handshakeUpToTheClientsFinished()
            val finished = pair.sends(pair.client)
            pair.elapse(DEFAULT_PATH_LATENCY)
            pair.deliver(finished, pair.server)
            pair.sends(pair.server) // HANDSHAKE_DONE is lost.
            val streams = List(3) { QuicStreamId(it * 4L) }
            streams.forEach {
                pair.streamSend(pair.client, it, "request", fin = true)
                pair.sends(pair.client)
            }
            repeat(streams.size) {
                val probes = pair.clientPto()
                // Two datagrams a PTO (RFC 9002 §6.2.4): the probe with a request behind it, for a server that has
                // not got the Finished, and a request alone, which is all a confirmed server reads.
                assertEquals(listOf(listOf("Handshake", "1-RTT"), listOf("1-RTT")), probes.map { p -> p.packetTypes }, "PTO $it")
                pair.deliver(probes.drop(1), pair.server)
            }
            assertEquals(streams.map { 7 to true }, streams.map { pair.readAll(pair.server, it) })
        }

    @Test
    fun eitherProbeAloneCarriesAClientsUnansweredInitial() {
        for (arrives in 0..1) {
            eachRecovery { pair ->
                assertTrue(pair.sends(pair.client).isNotEmpty(), "the ClientHello is lost")
                val probes = pair.clientPto()
                assertEquals(List(2) { listOf("Initial") }, probes.map { it.packetTypes })
                assertTrue(probes.all { it.bytes.size >= INITIAL_DATAGRAM }, "sizes ${probes.map { it.bytes.size }} (RFC 9000 §14.1)")
                pair.deliver(listOf(probes[arrives]), pair.server)
                pair.deliver(pair.sends(pair.server), pair.client)
                assertTrue(pair.established(pair.client), "probe $arrives alone brought the server's answer")
            }
        }
    }

    @Test
    fun theTwoProbesCarryAClientHelloOfTwoDatagrams() =
        eachRecovery(migrationSimOptions().withApplicationProtocols(longAlpns)) { pair ->
            assertEquals(2, pair.sends(pair.client).size, "the ClientHello takes two datagrams, both lost")
            pair.deliver(pair.clientPto(), pair.server)
            pair.deliver(pair.sends(pair.server), pair.client)
            assertTrue(pair.established(pair.client), "one PTO brought the server's answer")
        }

    @Test
    fun eitherProbeAloneCarriesAClientsUnansweredFinished() {
        for (arrives in 0..1) {
            eachRecovery { pair ->
                pair.handshakeUpToTheClientsFinished()
                assertTrue(pair.sends(pair.client).isNotEmpty(), "the Finished is lost")
                val probes = pair.clientPto()
                assertEquals(List(2) { listOf("Handshake") }, probes.map { it.packetTypes })
                pair.deliver(listOf(probes[arrives]), pair.server)
                assertTrue(pair.established(pair.server), "probe $arrives alone completed the server's handshake")
            }
        }
    }

    /** Racing candidates that never answer send this much each and no more: two probes a PTO, the PTOs further apart each time. */
    @Test
    fun anUnansweredConnectSendsTwoProbesAPtoAndBacksOff() =
        eachRecovery { pair ->
            assertEquals(1, pair.sends(pair.client).size, "the first flight is one datagram")
            val waits =
                List(BACKOFFS) {
                    val wait = checkNotNull(pair.nextTimer(pair.client))
                    assertEquals(2, pair.clientPto().size, "PTO $it")
                    wait
                }
            waits.zipWithNext { wait, next -> assertEquals(wait * 2, next, "waits $waits") }
        }

    /** A race's loser is closed while its handshake is unanswered: the probes it owes leave with nothing. */
    @Test
    fun aCandidateGivenUpSendsNoProbes() =
        eachRecovery { pair ->
            pair.sends(pair.client)
            pair.elapse(checkNotNull(pair.nextTimer(pair.client)), firing = listOf(pair.client))
            pair.closeWith(pair.client, QuicError.NoError)
            assertTrue(pair.sends(pair.client).size <= 1, "at most the close itself")
        }

    @Test
    fun aClientWithNothingToReSendProbesOnce() =
        eachRecovery { pair ->
            pair.deliver(pair.sends(pair.client), pair.server)
            // Its ServerHello and acknowledgement arrive, the rest of its flight does not.
            pair.deliver(pair.sends(pair.server).take(1), pair.client)
            assertTrue(!pair.established(pair.client), "the first datagram is not the whole flight")
            pair.sends(pair.client)
            assertEquals(1, pair.clientPto().size)
        }

    @Test
    fun aServersFirstHandshakePtoIsOneFlight() =
        eachRecovery { pair ->
            pair.deliver(pair.sends(pair.client), pair.server)
            val flight = pair.sends(pair.server)
            assertEquals(flight.map { it.packetTypes }, pair.serverPto().map { it.packetTypes })
        }

    @Test
    fun aRetriedClientProbesTwice() =
        eachRecovery { pair ->
            val hello = pair.sends(pair.client).single()
            val probes = pair.clientPto()
            (listOf(hello) + probes).forEach { pair.deliver(listOf(pair.retryOf(it)), pair.client) }
            val retried = pair.sends(pair.client)
            assertEquals(listOf(listOf("Initial")), retried.map { it.packetTypes }, "one Retry is answered, the others are not")
            assertEquals(List(2) { listOf("Initial") }, pair.clientPto().map { it.packetTypes })
        }

    @Test
    fun anInitialProbeReSendsNoEarlyData() {
        val enableEarlyData: (QuicheConfig) -> Unit = { simEnv().api.configEnableEarlyData(it) }
        val server = migrationSimOptions().forServer().withEarlyDataRule(EarlyDataRule.Accepted)
        var session = ByteArray(0)
        eachRecovery(serverOptions = server, configureClient = enableEarlyData) { pair ->
            pair.connected()
            session = pair.onClock(pair.client) { pair.session() }
        }
        eachRecovery(serverOptions = server, configureClient = enableEarlyData) { pair ->
            pair.resume(session)
            val first = pair.sends(pair.client)
            assertEquals(7, pair.streamSend(pair.client, REQUEST, "request", fin = true))
            val early = first + pair.sends(pair.client)
            assertTrue(early.any { "0-RTT" in it.packetTypes }, "sent ${early.map { it.packetTypes }}")
            repeat(2) { assertEquals(List(2) { listOf("Initial") }, pair.clientPto().map { it.packetTypes }) }
        }
    }

    @Test
    fun anUnvalidatedServersProbesStayWithinThreeTimesWhatItReceived() =
        eachRecovery { pair ->
            val hello = pair.sends(pair.client)
            pair.deliver(hello, pair.server)
            var sent = pair.sends(pair.server).sumOf { it.bytes.size }
            repeat(6) {
                val wait = pair.nextTimer(pair.server) ?: return@repeat
                pair.elapse(wait, firing = listOf(pair.server))
                sent += pair.sends(pair.server).sumOf { it.bytes.size }
            }
            val received = hello.sumOf { it.bytes.size }
            assertTrue(sent <= 3 * received, "sent $sent bytes having received $received")
        }

    /** A server's HANDSHAKE_DONE and ticket lost, then their probe, then the response to a request sent before either. */
    private fun QuichePairByHand.ticketsThenResponseLost() {
        handshakeUpToTheClientsFinished()
        val finished = sends(client)
        streamSend(client, REQUEST, "request", fin = true)
        val request = sends(client)
        elapse(DEFAULT_PATH_LATENCY)
        deliver(finished, server)
        assertTrue(sends(server).isNotEmpty(), "the server sends HANDSHAKE_DONE and its ticket")
        assertTrue(serverPto().isNotEmpty(), "and probes for them")
        deliver(request, server)
        assertEquals(7 to true, readAll(server, REQUEST))
        assertEquals(RESPONSE.length, streamSend(server, REQUEST, RESPONSE, fin = true))
        assertTrue(sends(server).isNotEmpty(), "the server sends its response")
    }

    private fun QuichePairByHand.connected() {
        handshakeUpToTheClientsFinished()
        exchange(DEFAULT_PATH_LATENCY) { true }
    }

    /** Enough protocol names that the ClientHello takes two datagrams. */
    private val longAlpns = List(LONG_ALPNS) { ApplicationProtocol("$it".padEnd(LONG_ALPN, 'p')) }

    private fun QuichePairByHand.session(): ByteArray {
        val api = simEnv().api
        val length = api.connSession(client, 0L, 0)
        assertTrue(length > 0, "the client holds a ticket")
        return native(length) { buffer ->
            api.connSession(client, buffer.address, length)
            buffer.position(0)
            buffer.readByteArray(length)
        }
    }

    private fun QuichePairByHand.resume(session: ByteArray) =
        native(session.size) { buffer ->
            buffer.writeBytes(session)
            assertEquals(0, onClock(client) { simEnv().api.connSetSession(client, buffer.address, session.size) })
        }

    /** The Retry a server answers [initial] with. */
    private fun QuichePairByHand.retryOf(initial: QuichePairByHand.Datagram): QuichePairByHand.Datagram {
        val bytes = initial.bytes
        val dcidLength = bytes[DCID_LENGTH_AT].toInt()
        val scidLengthAt = DCID_LENGTH_AT + 1 + dcidLength
        val scidLength = bytes[scidLengthAt].toInt()
        return native(bytes.size) { packet ->
            packet.writeBytes(bytes)
            native(INITIAL_DATAGRAM) { out ->
                val dcid = packet.address + DCID_LENGTH_AT + 1
                val scid = packet.address + scidLengthAt + 1
                // The server's new id and the token may be any bytes: both are the Initial's own.
                val length =
                    simEnv().api.retry(
                        scid,
                        scidLength,
                        dcid,
                        dcidLength,
                        newScidAddr = scid,
                        newScidLen = scidLength,
                        tokenAddr = dcid,
                        tokenLen = dcidLength,
                        version = QUIC_V1,
                        outAddr = out.address,
                        outLen = INITIAL_DATAGRAM,
                    )
                assertTrue(length > 0, "quiche_retry answered $length")
                out.position(0)
                QuichePairByHand.Datagram(out.readByteArray(length), initial.clientEndpoint)
            }
        }
    }

    private val PlatformBuffer.address get() = nativeMemoryAccess!!.nativeAddress.toLong()

    private inline fun <T> native(
        size: Int,
        use: (PlatformBuffer) -> T,
    ): T {
        val buffer = BufferPool.io.allocate(size.bytes)
        return try {
            use(buffer)
        } finally {
            buffer.freeNativeMemory()
        }
    }

    private fun QuichePairByHand.serverPto() = pto(server)

    private fun QuichePairByHand.clientPto() = pto(client)

    /** What [conn] sends at its next timer. */
    private fun QuichePairByHand.pto(conn: QuicheConn): List<QuichePairByHand.Datagram> {
        elapse(checkNotNull(nextTimer(conn)) { "no timer is armed: ${closed(conn)}" }, firing = listOf(conn))
        return sends(conn)
    }

    /** One packet a stream, all lost; every probe arrives and no acknowledgement does. Two streams a PTO, so half as many PTOs. */
    private fun assertEachStreamArrives(
        pair: QuichePairByHand,
        from: QuicheConn,
        to: QuicheConn,
        streams: List<QuicStreamId>,
    ) {
        streams.forEach {
            assertEquals(4, pair.streamSend(from, it, "data", fin = true))
            assertEquals(1, pair.sends(from).size)
        }
        repeat((streams.size + 1) / 2) { pair.deliver(pair.pto(from), to) }
        assertEquals(streams.map { 4 to true }, streams.map { pair.readAll(to, it) })
    }

    private fun eachRecovery(
        options: QuicClientOptions = migrationSimOptions(),
        serverOptions: QuicServerOptions = options.forServer(),
        configureClient: (QuicheConfig) -> Unit = {},
        run: suspend (QuichePairByHand) -> Unit,
    ) {
        for (congestion in listOf(CongestionControl.Bbr2, CongestionControl.Cubic())) {
            recordedTest {
                val pair =
                    QuichePairByHand.open(
                        simEnv(),
                        options.withCongestionControl(congestion),
                        configureClient,
                        serverOptions.withCongestionControl(congestion),
                    )
                try {
                    run(pair)
                } finally {
                    pair.close()
                }
            }
        }
    }

    private companion object {
        val REQUEST = QuicStreamId(0)
        val RESPONSE = "r".repeat(1024)
        const val STREAMS = 12
        const val UNI_STREAMS = 3
        const val SESSION_TURNS = 4
        const val DATAGRAM = 100
        const val INITIAL_DATAGRAM = 1200
        const val QUIC_V1 = 1
        const val BACKOFFS = 4
        const val LONG_ALPNS = 8
        const val LONG_ALPN = 200

        /** After the first byte and the version (RFC 9000 §17.2). */
        const val DCID_LENGTH_AT = 5
    }
}
