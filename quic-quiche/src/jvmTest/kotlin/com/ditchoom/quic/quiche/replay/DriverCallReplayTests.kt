package com.ditchoom.quic.quiche.replay

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicFullHandshakeReason
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.StreamPriority
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.Urgency
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.MigrationSimEnv
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.core.edge.ConnectionPhase
import com.ditchoom.quic.quiche.core.edge.CoreConnection
import com.ditchoom.quic.quiche.core.edge.DatagramSize
import com.ditchoom.quic.quiche.core.edge.EdgeEnd
import com.ditchoom.quic.quiche.core.edge.End
import com.ditchoom.quic.quiche.core.edge.FakeDatagramLink
import com.ditchoom.quic.quiche.core.edge.OwnedWrites
import com.ditchoom.quic.quiche.core.edge.TestCertificate
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.acceptStream
import com.ditchoom.quic.quiche.core.edge.clocks
import com.ditchoom.quic.quiche.core.edge.coreCertPath
import com.ditchoom.quic.quiche.core.edge.coreTlsConfig
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.edge.writeAndFree
import com.ditchoom.quic.quiche.core.edge.writeFullyFreeing
import com.ditchoom.quic.quiche.core.observe.DriverCall
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.quiche.core.testing.withLo
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.quic.quiche.jvmSimSkips
import com.ditchoom.quic.read
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionMemory
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a driver does to quiche besides datagrams, writes and timeouts is in its recording: two core ends on the virtual
 * network record a scenario, and a fresh quiche pair put through the two recordings follows them whole. The same recordings
 * without the records a scenario is about leave their course, so a replay needs each of them.
 */
class DriverCallReplayTests {
    private class Recorded(
        val client: List<TraceEvent>,
        val server: List<TraceEvent>,
    ) {
        fun calls(call: DriverCall) = (client + server).count { it is TraceEvent.DriverCall && it.call == call.name }

        fun without(vararg calls: DriverCall): Recorded {
            val names = calls.map { it.name }
            val cut = { events: List<TraceEvent> -> events.filterNot { it is TraceEvent.DriverCall && it.call in names } }
            return Recorded(cut(client), cut(server))
        }

        /** Through the text a file holds, as a walk's recording comes. */
        suspend fun course() = replayRecording(environment(), run(SETUP)).course

        /** How many datagrams of 1200 bytes [end] sent once its handshake was over. */
        fun probes(end: List<TraceEvent>) =
            end.filterIsInstance<TraceEvent.DgramOut>().count {
                it.payloadHex.length == 2 * WALKS_LARGEST && packetSpans(bytesOf(it.payloadHex)).first().kind == PacketKind.OneRtt
            }

        fun run(setup: TransportSetup): RecordedRun {
            val text = { events: List<TraceEvent> -> TraceEvent.parseAll(events.joinToString("\n")) }
            return assertIs<RecordingToRun.Converted.Run>(
                RecordingToRun.convert("calls", ALPN, text(client), text(server), setup, setup),
            ).run
        }
    }

    /** The recordings of the last connection [scenario] made. */
    private fun recording(
        options: (QuicClientOptions) -> QuicClientOptions = { it },
        network: FakeDatagramLink.() -> Unit = {},
        setup: TransportSetup = SETUP,
        certificate: TestCertificate = TestCertificate.Rsa2048,
        scenario: suspend CoroutineScope.(VirtualPair) -> Unit,
    ): Recorded {
        val clients = CopyOnWriteArrayList<CopyOnWriteArrayList<TraceEvent>>()
        val served = CopyOnWriteArrayList<CopyOnWriteArrayList<TraceEvent>>()
        val into = { all: MutableList<CopyOnWriteArrayList<TraceEvent>> ->
            Tracing.Captured(
                QuicTraceCapture.perConnection {
                    CopyOnWriteArrayList<TraceEvent>().also { all += it }.let { held ->
                        TraceSink {
                            held +=
                                it
                        }
                    }
                },
            )
        }
        val plain = setup.toOptions(ALPN)
        clientOptions = options(plain).withTrace(into(clients))
        serverOptions = setup.toOptions(ALPN).withTrace(into(served))
        VirtualPair.with(
            clientOptions,
            serverOptions = { serverOptions.forServer() },
            network = network,
            tls = coreTlsConfig(certificate),
        ) { pair ->
            scenario(pair)
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            pair.runFor(1.seconds)
        }
        // Delivery trails recording: the last line of an ended connection is its state.
        val whole = { events: List<TraceEvent> -> events.any { it is TraceEvent.State && it.name.endsWith(".Closed") } }
        val limit = System.nanoTime() + 10.seconds.inWholeNanoseconds
        while (!(whole(clients.last()) && whole(served.last())) && System.nanoTime() < limit) Thread.onSpinWait()
        return Recorded(clients.last().toList(), served.last().toList())
    }

    private fun assertNeeds(
        recorded: Recorded,
        vararg calls: DriverCall,
    ): Unit =
        recordedBlocking {
            for (call in calls) {
                assertTrue(recorded.calls(call) > 0, "the scenario records $call")
            }
            assertEquals(RunCourse.FollowedRecording, recorded.course(), "the recording as it is")
            assertIs<RunCourse.LeftRecording>(recorded.without(*calls).course(), "a recording without ${calls.toList()} is another course")
            Unit
        }

    @Test
    fun aKeepAlivePing() =
        assertNeeds(
            recording(
                { it.withKeepAlive((KeepAlivePolicy.Every.of(2.seconds) as KeepAlivePolicy.Every.Made.Ok).policy) },
            ) { it.runFor(7.seconds) },
            DriverCall.Ping,
        )

    /** The first flight is lost, so the first timeout is timed by the round trip the client assumed. */
    @Test
    fun theFirstRoundTripAssumed() =
        assertNeeds(recording(network = { dropNext(End.Client, 1) }) { it.runFor(1.seconds) }, DriverCall.FirstRtt)

    @Test
    fun aResumedSession() {
        val recorded =
            recording { pair ->
                pair.accept()
                pair.reconnect(clientOptions)
                pair.runFor(1.seconds)
            }
        assertNeeds(recorded, DriverCall.Resumed)
    }

    /**
     * A server started anew declines the ticket of the one before it, and nothing but the length of the client's first packet tells that there was
     * one. Its bytes count towards the first probe, which small exchanges reach a few bytes at a time.
     */
    @Test
    fun aTicketTheServerDeclined() {
        val recorded =
            recording(setup = WALKS) { pair ->
                pair.accept()
                val held = QuicSessionMemory(pair.clocks())
                clientOptions = clientOptions.withSessionStore(QuicSessionStore.InMemory(held))
                val first = pair.reconnect(clientOptions).connection
                pair.runUntil { first.sessionTicket.value is QuicSessionTicketState.Issued }
                val ticket = assertIs<QuicSessionTicketState.Issued>(first.sessionTicket.value).ticket
                pair.restartServer(serverOptions.forServer())
                // As when the system gives the new server the port of the one before it.
                held.keep(QuicSessionKey.of(Host("localhost"), Port(pair.server.port), clientOptions), ticket)
                val client = pair.reconnect(clientOptions).connection
                pair.runUntil { client.state.value is ConnectionPhase.Established }
                pair.runFor(pair.oneWay * 4)
                val offered = QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.TicketNotResumed)
                assertEquals<QuicResumptionOutcome>(offered, client.resumption)
                val server = pair.accept()
                launch { runCatching { while (true) echoOne(server) } }
                repeat(PAST_THE_PROBE) { transfer(pair, TINY) }
            }
        assertEquals(1, recorded.probes(recorded.client), "the client's probes of its path")
        recordedBlocking {
            val run = recorded.run(WALKS)
            assertEquals(RunCourse.FollowedRecording, replayRecording(fittedTo(environment(), run), run).course)
        }
    }

    /**
     * Where no datagram may be longer than 1200 bytes, neither is a probe: the replay's server, whose longer certificate brings it to 24,000 bytes
     * sooner, waits with it for the recorded one.
     */
    @Test
    fun aProbeNoLongerThanAnyDatagram() {
        val recorded =
            recording(setup = WALKS) { pair ->
                val server = pair.accept()
                launch { runCatching { while (true) echoOne(server) } }
                repeat(PAST_THE_PROBE) { transfer(pair, TINY) }
            }
        assertEquals(1, recorded.probes(recorded.server), "the server's probes of its path")
        recordedBlocking {
            val longer = certified(environment(), LONGER_CERTIFICATE)
            assertEquals(RunCourse.FollowedRecording, replayRecording(longer, recorded.run(WALKS)).course)
        }
    }

    /** A sink given to every attempt of one dial holds all their lines, and no line says whose it is: such a file is refused by name. */
    @Test
    fun aFileOfTwoConnectionsIsNoRecordingOfOne() {
        val recorded = recording { it.runFor(1.seconds) }
        val converted = RecordingToRun.convert("two", ALPN, recorded.client + recorded.client, recorded.server, SETUP, SETUP)
        assertEquals(2, assertIs<RecordingToRun.Converted.SeveralConnections>(converted).count)
    }

    /** The recorded server's certificate is not known, only how long its flight was: the replay's is as long, to the byte. */
    @Test
    fun aCertificateAsLongAsTheRecordedOne() {
        val recorded = recording { it.runFor(1.seconds) }
        recordedBlocking {
            val run = recorded.run(SETUP)
            val short = environment(TestCertificate.EcdsaP256)
            assertNotEquals(run.serverFlight, replayedServerFlight(short, run), "a certificate of another length")
            assertEquals(run.serverFlight, replayedServerFlight(fittedTo(short, run), run))
        }
    }

    /** What the running scenario's client connects with. */
    private lateinit var clientOptions: QuicClientOptions
    private lateinit var serverOptions: QuicClientOptions

    @Test
    fun aMoveToAnotherAddress() {
        val recorded =
            recording { pair ->
                val server = pair.accept()
                launch { runCatching { while (true) echoOne(server) } }
                transfer(pair, SMALL)
                pair.client.parts.migrate(ANY, RttPrior.CONFIGURED, pair.freshNetwork())
                transfer(pair, SMALL)
                pair.runFor(3.seconds)
                transfer(pair, SMALL)
            }
        assertNeeds(recorded, DriverCall.PathProbed, DriverCall.PathMigrated)
        assertNeeds(recorded, DriverCall.ArrivedOn, DriverCall.LeavesOn)
        assertNeeds(recorded, DriverCall.ProbeNow)
    }

    @Test
    fun aNatThatGivesTheClientAnotherAddress() {
        val recorded =
            recording { pair ->
                val server = pair.accept()
                launch { runCatching { while (true) echoOne(server) } }
                transfer(pair, SMALL)
                pair.natSees = { it.withLo(REBOUND_HOST) }
                transfer(pair, SMALL)
                pair.runFor(3.seconds)
            }
        assertNeeds(recorded, DriverCall.ArrivedOn, DriverCall.LeavesOn)
    }

    @Test
    fun theNetworkIsBack() {
        val recorded =
            recording { pair ->
                pair.runFor(1.seconds)
                pair.client.connection.network(NetworkChange.Gone)
                pair.runFor(100.milliseconds)
                pair.client.connection.network(NetworkChange.Usable)
                pair.runFor(1.seconds)
            }
        assertNeeds(recorded, DriverCall.ProbeNow)
    }

    /** More than a stream's window goes each way, so each end tells the other how far it has read. */
    @Test
    fun howMuchTheApplicationRead() {
        val recorded =
            recording { pair ->
                val server = pair.accept()
                launch { runCatching { while (true) echoOne(server) } }
                transfer(pair, LARGE)
            }
        assertNeeds(recorded, DriverCall.StreamRead)
    }

    /** The application's own word on its streams: a priority, a reset of what it sends, and a stop of what it reads. */
    @Test
    fun whatTheApplicationSaysAboutItsStreams() {
        val recorded =
            recording { pair ->
                pair.accept()
                val connection = pair.client.connection
                val reset = connection.halves.openBidirectional()
                val stopped = connection.halves.openBidirectional()
                for (stream in listOf(reset, stopped)) OwnedWrites(stream.send).writeAndFree(filled(SMALL), 30.seconds)
                connection.prioritizeSending(reset.id, StreamPriority.Default.withUrgency(Urgency.Highest))
                pair.runFor(100.milliseconds)
                reset.send.reset(QuicAppErrorCode(5), AbortWhy.AppAsked)
                // A datagram of its own each: a replay is held to the datagrams, not to the frames in one.
                pair.runFor(1.seconds)
                stopped.receive.stop(QuicAppErrorCode(6))
                pair.runFor(1.seconds)
            }
        assertTrue(recorded.calls(DriverCall.StreamPriority) > 0)
        assertNeeds(recorded, DriverCall.StreamReset)
        assertNeeds(recorded, DriverCall.StreamStopped)
    }

    /** A request the server read to its end comes again, as the server's datagrams were lost: its end is read once, and its credit given once. */
    @Test
    fun aRequestThatComesAgainEndsOnce() {
        val credit = ArrayList<Long>()
        val recorded =
            recording { pair ->
                val server = pair.accept()
                launch { runCatching { while (true) echoOne(server) } }
                transfer(pair, SMALL)
                pair.runFor(1.seconds)
                repeat(REPEATS) {
                    credit += pair.clientStreamsLeft()
                    pair.lose(End.Server, 2)
                    transfer(pair, SMALL)
                    pair.runFor(1.seconds)
                }
                credit += pair.clientStreamsLeft()
            }
        val ends =
            recorded.server
                .map { it.toString().split(' ') }
                .filter { it[2] == "CALL" && it[3] == DriverCall.StreamRead.name && it[6].toLong() >= END_OF_STREAM }
                .groupingBy { it[5] }
                .eachCount()
        assertEquals(REPEATS + 1, ends.size, "streams read to their end: $ends")
        assertTrue(ends.values.all { it == 1 }, "ends read of each stream: $ends")
        assertTrue(credit.all { it <= credit.first() + REPEATS }, "the streams the client may open: $credit")
    }

    /** quiche's pacer wants a datagram on the wire after it was written, and the recording has that later time: a replay writes it before what came next. */
    @Test
    fun aPacedDatagramIsWrittenBeforeWhatTheEndDidNext() {
        val client =
            TraceEvent.parseAll(
                "v1 100 DGRAM_OUT 2 4:1:0:7f000001 4000\nv1 900 DGRAM_OUT 2 4:1:0:7f000001 4001\nv1 300 PASS 2 All",
            )
        val run = assertIs<RecordingToRun.Converted.Run>(RecordingToRun.convert("paced", ALPN, client, emptyList(), SETUP, SETUP)).run
        assertEquals(
            listOf(100L, 300L),
            run.client.actions
                .filterIsInstance<EndAction.Wrote>()
                .map { it.at.inWholeNanoseconds },
        )
    }

    /** No line a driver's call makes names an address, a host or a token: only the call, a path's number and two numbers. */
    @Test
    fun aCallNamesNoAddress() {
        val recorded = recording { it.runFor(1.seconds) }
        val lines = (recorded.client + recorded.server).filterIsInstance<TraceEvent.DriverCall>().map { it.toString() }
        assertTrue(lines.isNotEmpty())
        val names = DriverCall.entries.joinToString("|") { it.name }
        for (line in lines) assertTrue(Regex("v1 \\d+ CALL ($names) \\d+ -?\\d+ -?\\d+").matches(line), line)
    }

    /** Writes [bytes] on a new stream and waits, on the pair's time, until the server's echo of them ended. */
    private suspend fun CoroutineScope.transfer(
        pair: VirtualPair,
        bytes: Int,
    ) {
        var back = 0
        var done = false
        val stream = pair.client.connection.openStream()
        launch {
            var left = bytes
            while (left > 0) {
                val chunk = minOf(left, CHUNK)
                stream.writeFullyFreeing(filled(chunk), 30.seconds)
                left -= chunk
            }
            (stream as OwnedHalfCloseable).finishWriting()
        }
        launch {
            while (true) {
                when (val read = stream.read(30.seconds).bufferOrNull()) {
                    is ReadBuffer -> {
                        back += read.remaining()
                        read.freeIfNeeded()
                    }
                    else -> break
                }
            }
            done = true
        }
        pair.runUntil(within = 60.seconds) { done }
        assertEquals(bytes, back)
    }

    private suspend fun CoroutineScope.echoOne(server: CoreConnection) {
        val stream = server.acceptStream()
        launch {
            while (true) {
                when (val read = stream.read(30.seconds).bufferOrNull()) {
                    is ReadBuffer -> stream.writeFullyFreeing(read, 30.seconds)
                    else -> break
                }
            }
            (stream as OwnedHalfCloseable).finishWriting()
        }
    }

    private fun filled(bytes: Int): PlatformBuffer =
        BufferPool.io.allocate(bytes.bytes).apply {
            repeat(bytes) { writeByte('x'.code.toByte()) }
            resetForRead()
        }

    private companion object {
        /** quiche with the certificate the virtual server has: the size of its flight is part of the course. */
        fun environment(certificate: TestCertificate = TestCertificate.Rsa2048): MigrationSimEnv {
            val base = jvmMigrationSimEnv(jvmSimSkips())
            return MigrationSimEnv(
                base.api,
                coreCertPath(certificate.chain),
                coreCertPath(certificate.key),
                base.codec,
                base.draws,
                base.skips,
            )
        }

        const val ALPN = "test"
        val SETUP = TransportSetup(activeMigration = ActiveMigration.Allowed)

        /** A walk's ends: no datagram of theirs is longer than 1200 bytes, a probe included, which comes after 24,000. */
        val WALKS = SETUP.copy(largest = 1200.bytes, datagramSize = DatagramSize.Probed)
        const val WALKS_LARGEST = 1200
        const val TINY = 24

        /** So many exchanges of [TINY] bytes that either end sent more than 24,000. */
        const val PAST_THE_PROBE = 400

        /** With its key's signature, some hundred bytes more than [TestCertificate.Rsa2048] and its own: more than one exchange's. */
        const val LONGER_CERTIFICATE = 1_100
        const val SMALL = 600
        const val CHUNK = 16_384
        const val REPEATS = 3

        /** The bit of a recorded read that says the stream ended with it. */
        const val END_OF_STREAM = 1L shl 32
        const val LARGE = 3_000_000
        val ANY = PeerKey.v4(0, 0L)

        /** 127.0.0.10. */
        const val REBOUND_HOST = 0x7F00000AL
    }
}
