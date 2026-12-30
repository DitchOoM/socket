package com.ditchoom.quic.quiche.replay

import com.ditchoom.address.Host
import com.ditchoom.address.IpFamily
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.NO_TIMEOUT_NANOS
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.conn.FLIGHT_RING_TYPE
import com.ditchoom.quic.quiche.core.conn.FlightSize
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.conn.TurnTime
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.edge.CORE_TEST_IDLE
import com.ditchoom.quic.quiche.core.edge.ConnectDeadline
import com.ditchoom.quic.quiche.core.edge.DatagramSize
import com.ditchoom.quic.quiche.core.edge.TestCertificate
import com.ditchoom.quic.quiche.core.edge.accept
import com.ditchoom.quic.quiche.core.edge.acceptStream
import com.ditchoom.quic.quiche.core.edge.coreConnect
import com.ditchoom.quic.quiche.core.edge.coreServe
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.coreTlsConfig
import com.ditchoom.quic.quiche.core.edge.echoOver
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.observe.CLAIM_ENDED
import com.ditchoom.quic.quiche.core.observe.DriverCall
import com.ditchoom.quic.quiche.core.observe.MORE_PATHS
import com.ditchoom.quic.quiche.core.observe.RECORDING_EDITION
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.toPeerKey
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.quic.quiche.jvmSimSkips
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.quiche.trace.Losses
import com.ditchoom.quic.read
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.testkit.flight.TestFlights
import com.ditchoom.testkit.flight.TestName
import com.ditchoom.testkit.flight.TraceFile
import com.ditchoom.testkit.flight.holdingALoopOnPurpose
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.trace.TraceDirection
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TracePath
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A core client and a core server, each recording through its trace capture, echo over a link that loses the client's
 * first data datagram. The two recordings become one [RecordedRun] ([RecordingToRun]): each end's driver's actions, in
 * its order, on its clock. A fresh quiche pair put through it follows both recordings whole, every datagram in its place
 * and each connection ending as recorded, and does so the same way twice: the recordings, not the run, decide what
 * happens.
 */
class CoreRecordingReplayTests {
    /** Loses the client's first datagram that carries the payload ([carriesPayload]); sends the rest itself. */
    private class LossyLink(
        private val real: EndpointLinks,
        private val host: ClientHost,
    ) : EndpointLinks by real {
        private var ordinal = 0
        val dropped = CopyOnWriteArrayList<Int>()

        /** Every datagram the client handed the link, lost or not. */
        val sent: Int get() = ordinal

        /** What the link counted, in order: for a failure's report, which datagram its recording lacks and when it left. */
        val handed = CopyOnWriteArrayList<Handed>()

        /** How many datagrams each receive call returned, in order. */
        val received = CopyOnWriteArrayList<Int>()

        /** Whether the client's socket is still open: it closes once the connection's linger is over. */
        @Volatile var socket = Socket.Open
            private set

        override fun close(): SocketClosed = real.close().also { socket = Socket.Closed }

        /** Where a stalling host's two stalls stand. */
        @Volatile private var stall = Stall.Ahead

        /** How late a stalling host reads the server's datagrams after its payload is lost; zero for any other host. */
        private val readStall =
            when (host) {
                ClientHost.StalledAroundConfirmation -> PAST_THE_PROBE
                ClientHost.StalledPastItsNextProbe -> PAST_THE_NEXT_PROBE
                ClientHost.Fast, ClientHost.SlowToRead, ClientHost.SlowToAnswer, ClientHost.LateForTimers, ClientHost.ColdToSend,
                ClientHost.SlowToSetUp, ClientHost.SlowAfterItsTimer,
                -> Duration.ZERO
            }

        override fun receive(
            ticket: SocketTicket,
            into: ReceiveBatch,
        ): ReceiveResult =
            real.receive(ticket, into).also {
                received += into.count
                // A slow host reaches quiche well after its socket read returned.
                if (host == ClientHost.SlowToRead &&
                    into.count > 0
                ) {
                    holdingALoopOnPurpose(
                        "the replayed stall is a real block on the loop, the thing under test",
                    ) { Thread.sleep(SLOW.inWholeMilliseconds) }
                }
                if (readStall > Duration.ZERO && stall == Stall.Ahead && dropped.isNotEmpty() && into.count > 0) {
                    stall = Stall.ReadLate
                    holdingALoopOnPurpose("the replayed stall is a real block on the loop, the thing under test") {
                        Thread.sleep(readStall.inWholeMilliseconds)
                    }
                }
            }

        /** One single-datagram batch per lane: each datagram the link keeps goes to the real socket on its own. */
        private val single = java.util.concurrent.ConcurrentHashMap<Int, SendBatch>()

        override fun send(batch: SendBatch): BatchSent {
            val one =
                single.computeIfAbsent(batch.lane) { lane ->
                    val bytes =
                        (
                            NativeBytes.of(
                                BufferFactory.Default.allocate(batch.limits.maxDatagramSize.bytes),
                            ) as Addressed.Native
                        ).bytes
                    SendBatch(bytes, BatchLimits(1, batch.limits.maxDatagramSize), lane)
                }
            for (n in 0 until batch.pending) {
                val this0 = ordinal++
                val hex = hexOf(batch.storage, batch.offsetOf(n), batch.lengthOf(n))
                handed += Handed(this0, System.nanoTime(), Thread.currentThread().name, hex)
                if (dropped.isEmpty() && carriesPayload(hex)) {
                    dropped += this0
                    continue
                }
                one.storage.copyFrom(batch.storage, batch.offsetOf(n), 0, batch.lengthOf(n))
                one.commit(batch.lengthOf(n), batch.writtenOf(n), batch.targetOf(n))
                real.send(one)
                one.took(one.pending)
            }
            // The host stalls again after sending its answer, before its loop's next pass.
            if (stall == Stall.ReadLate) {
                stall = Stall.Over
                holdingALoopOnPurpose(
                    "the replayed stall is a real block on the loop, the thing under test",
                ) { Thread.sleep(LATE.inWholeMilliseconds) }
            }
            return BatchSent.All
        }
    }

    /**
     * Where a client's recording stands on its close. The close travels in the last datagram the client sent at or before
     * it recorded closing; until it records closing, the last datagram it holds is an earlier one, and a server closed
     * on that one's arrival closes before the client's close reaches it.
     */
    internal sealed interface RecordedClose {
        /** The client has not recorded closing. */
        data object NotYet : RecordedClose

        /** The datagram, as hex, that carried the close. */
        class Sent(
            val hex: String,
        ) : RecordedClose

        companion object {
            fun of(recording: List<TraceEvent>): RecordedClose {
                val closing = recording.filterIsInstance<TraceEvent.State>().firstOrNull { it.name.endsWith(CLOSED) } ?: return NotYet
                val sent = recording.filterIsInstance<TraceEvent.DgramOut>().lastOrNull { it.at <= closing.at } ?: return NotYet
                return Sent(sent.payloadHex)
            }

            private const val CLOSED = ".Closed"
        }
    }

    /** The recordings this test last made or converted: written where CI keeps them when the test fails. */
    private var recordings = Recorded(emptyList(), emptyList(), 0)

    /**
     * Runs the replay test [test] (its method's name). When it fails, both recordings it last made or converted are
     * written under the flight directory, as `<class>/<test>.client.trace` and `.server.trace`, and the failure names them.
     */
    private fun replayTest(
        test: String,
        body: suspend () -> Unit,
    ) = recordedBlocking {
        skipOnMissingNativeLib(CoreRecordingReplayTests::class) {
            try {
                body()
            } catch (failed: AssertionError) {
                throw AssertionError("${failed.message}\n${writeRecordings(test)}", failed)
            }
        }
    }

    /** Writes [recordings] for [test]; says where they went, or that they could not be written. */
    private fun writeRecordings(test: String): String =
        TestFlights
            .writeTraces(
                TestName(CoreRecordingReplayTests::class.simpleName.orEmpty(), test),
                listOf(TraceFile("client", "replay client", recordings.client), TraceFile("server", "replay server", recordings.server)),
            ).note

    /** A datagram the link counted: its [ordinal], the [nanos] it was counted at, the [thread] that handed it, and its payload. */
    private class Handed(
        val ordinal: Int,
        val nanos: Long,
        val thread: String,
        val hex: String,
    )

    /**
     * Which datagrams the link counted that [recording] does not hold, and when each was counted against [snapshotNanos],
     * the time the recording was read: a datagram counted before it and missing was never recorded, one counted after it
     * left once the recording was taken.
     */
    private fun unrecorded(
        link: LossyLink,
        recording: List<TraceEvent>,
        snapshotNanos: Long,
    ): String {
        val held =
            recording
                .filterIsInstance<TraceEvent.DgramOut>()
                .groupingBy { it.payloadHex }
                .eachCount()
                .toMutableMap()
        val missing =
            link.handed.filter { sent ->
                val left = held[sent.hex] ?: 0
                if (left > 0) held[sent.hex] = left - 1
                left == 0
            }
        return missing.joinToString(prefix = "link datagrams the recording lacks: [", postfix = "]") {
            "#${it.ordinal} ${it.hex.length / 2} bytes ${(it.nanos - snapshotNanos) / NANOS_PER_MILLI} ms from the snapshot on ${it.thread}"
        }
    }

    private class Recorded(
        val client: List<TraceEvent>,
        val server: List<TraceEvent>,
        val lost: Int,
    )

    private enum class Stall { Ahead, ReadLate, Over }

    private enum class Socket { Open, Closed }

    /** How the client's host treats it. */
    private enum class ClientHost {
        Fast,

        /** It reaches quiche [SLOW] after each socket read that returned datagrams. */
        SlowToRead,

        /** It holds its thread for [SLOW] after quiche read each datagram, before it can answer. */
        SlowToAnswer,

        /** It wakes [LATE] after each of the client's timers falls due. */
        LateForTimers,

        /** Its first send call reaches quiche [ENTRY] after the host read its clock for it, as a cold downcall does. */
        ColdToSend,

        /** It takes [SETUP] to make its quiche connection after the trace's recorder was made for it. */
        SlowToSetUp,

        /** It holds its thread for [LATE] after running quiche's timeout, before it writes what the timeout made. */
        SlowAfterItsTimer,

        /**
         * After its payload is lost, it reads the server's next datagrams [PAST_THE_PROBE] late, past when the probe for
         * the payload falls due, then stalls [LATE] after sending its answer, before its loop runs again.
         */
        StalledAroundConfirmation,

        /**
         * As [StalledAroundConfirmation], but it reads the server's datagrams [PAST_THE_NEXT_PROBE] late, past when its
         * next probe falls due too; reading them, it learns the probe is not needed, and never runs that timer.
         */
        StalledPastItsNextProbe,
    }

    /** An echo of [PAYLOAD] bytes between a core client and a core server on [host], as the two of them recorded it. */
    private suspend fun recordAnEcho(host: ClientHost = ClientHost.Fast): Recorded = echo(host).recorded

    /** What [echo] made: the two recordings, and the time the client's turns read ([TurnTime.Held] on a pinned libquiche). */
    private class Echo(
        val recorded: Recorded,
        val clientTurn: TurnTime,
    )

    /** [recordAnEcho], with the time the client's loop gave its turns. */
    private suspend fun echo(host: ClientHost): Echo {
        val clientRecording = CopyOnWriteArrayList<TraceEvent>()
        val serverRecording = CopyOnWriteArrayList<TraceEvent>()
        val server =
            coreServe(
                mismatch = MismatchResponse.Fail,
                bind = InetSocketAddress("127.0.0.1", 0).toPeerKey(),
                // The replay's modelled server serves the RSA certificate: the recorded flight must have its shape.
                tls = coreTlsConfig(TestCertificate.Rsa2048),
                options =
                    coreTestOptions
                        .withTrace(
                            Tracing.Captured(QuicTraceCapture.sharing(TraceSink { serverRecording += it })),
                        ).forServer(),
                factory = BufferFactory.Default,
                api = loadQuicheApi(),
                readPolicy = Deadline.Within(10.seconds),
                writePolicy = Deadline.Within(10.seconds),
                config = ServerConfig(flight = BIG, flightArenaBytes = 1 shl 20, clocks = realClock.clocks),
                // The replay's modelled ends do not probe: a recording made with probes leaves the capture.
                datagramSize = DatagramSize.Configured,
                stack = testNetStack,
                clock = realClock,
            )
        val echo =
            CoroutineScope(Dispatchers.IO).launch {
                val connection = server.accept()
                val stream = connection.acceptStream()
                // The client closing the connection ends the echo; it is not a failure.
                try {
                    while (stream.read(10.seconds) { stream.writeFully(it, 10.seconds) } is ScopedReadResult.Data<*>) Unit
                } catch (closed: QuicCloseException) {
                    Unit
                }
            }
        val link = arrayOfNulls<LossyLink>(1)
        val clientTurn = arrayOfNulls<TurnTime>(1)
        val linger = LingerTold()
        try {
            val client =
                coreConnect(
                    mismatch = MismatchResponse.Fail,
                    host = Host("127.0.0.1"),
                    port = server.port,
                    identity = Host("localhost"),
                    options = coreTestOptions.withTrace(Tracing.Captured(QuicTraceCapture.sharing(TraceSink { clientRecording += it }))),
                    factory = BufferFactory.Default,
                    api =
                        when (host) {
                            ClientHost.SlowToAnswer -> SlowToAnswer(loadQuicheApi())
                            ClientHost.LateForTimers -> LateForTimers(loadQuicheApi())
                            ClientHost.ColdToSend -> ColdToSend(loadQuicheApi())
                            ClientHost.SlowToSetUp -> SlowToSetUp(loadQuicheApi())
                            ClientHost.SlowAfterItsTimer -> SlowAfterItsTimer(loadQuicheApi())
                            ClientHost.Fast,
                            ClientHost.SlowToRead,
                            ClientHost.StalledAroundConfirmation,
                            ClientHost.StalledPastItsNextProbe,
                            -> loadQuicheApi()
                        }.let { TellsItsLinger(it, linger) },
                    deadline = ConnectDeadline.after(10.seconds, realClock.clocks),
                    readPolicy = Deadline.Within(10.seconds),
                    writePolicy = Deadline.Within(10.seconds),
                    wrapIo = { real -> LossyLink(real, host).also { link[0] = it } },
                    flight = BIG,
                    datagramSize = DatagramSize.Configured,
                    loops = realClock.loops,
                )
            clientTurn[0] = TurnTime.of(client.loop.time, client.loop.clock)
            val payload = Random(3).nextBytes(PAYLOAD)
            assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
            // Recordings reach their sinks off the loop: wait until the client's holds every datagram its link sent and handed up.
            withTimeoutOrNull(5.seconds) {
                while (clientRecording.count { it is TraceEvent.DgramOut } < link[0]!!.sent ||
                    clientRecording.count { it is TraceEvent.DgramIn } < link[0]!!.received.sum()
                ) {
                    delay(10.milliseconds)
                }
            }
            client.connection.close(QuicError.NoError)
            // close() returns once the CONNECTION_CLOSE is sent, but the client lingers (RFC 9000 §10.2.1) and repeats
            // its close unprompted until the linger is over and its socket closes: only then has it sent its last
            // datagram. Each record reaches the sink off the loop after that. The linger is three of quiche's probe
            // timeouts, which a host slow over the first round trip makes seconds long.
            withTimeoutOrNull(linger.length + 5.seconds) {
                while (link[0]!!.socket == Socket.Open) delay(10.milliseconds)
                while (clientRecording.count { it is TraceEvent.DgramOut } < link[0]!!.sent) delay(10.milliseconds)
            }
            // The server closing first would never read the client's close, and the conversion would have it lost: the
            // server closes once it has recorded it. Seen under a loaded full suite: "expected:<1> but was:<2>".
            withTimeoutOrNull(5.seconds) {
                while (true) {
                    val close = RecordedClose.of(clientRecording)
                    if (close is RecordedClose.Sent && serverRecording.any { it is TraceEvent.DgramIn && it.payloadHex == close.hex }) break
                    delay(10.milliseconds)
                }
            }
        } finally {
            echo.cancel()
            server.close()
        }
        recordings = Recorded(clientRecording.toList(), serverRecording.toList(), link[0]!!.dropped.size)
        val snapshotNanos = System.nanoTime()
        assertEquals(1, link[0]!!.dropped.size, "the link lost the client's data datagram")
        assertEquals(Socket.Closed, link[0]!!.socket, "the client's linger ended and closed its socket")
        // The reading of the clock is evidence for the failure's message only: no assertion compares a time.
        val whatWasMissing = { unrecorded(link[0]!!, clientRecording.toList(), snapshotNanos) }
        assertEquals(
            link[0]!!.sent,
            clientRecording.count { it is TraceEvent.DgramOut },
            "the client's recording holds every datagram it sent; receive calls returned ${link[0]!!.received}; " + whatWasMissing(),
        )
        return Echo(Recorded(clientRecording.toList(), serverRecording.toList(), link[0]!!.dropped.size), clientTurn[0]!!)
    }

    /**
     * The run both ends of [recorded] recorded: each recording holds what its driver handed quiche, so nothing about either
     * end's application is told the conversion.
     */
    private fun runOf(
        recorded: Recorded,
        client: List<TraceEvent> = recorded.client,
        server: List<TraceEvent> = recorded.server,
    ): RecordedRun {
        recordings = Recorded(client, server, recorded.lost)
        val run = assertIs<RecordingToRun.Converted.Run>(convert(client, server)).run
        val read =
            run.server.actions
                .mapNotNull { (it as? EndAction.Read)?.from as? Origin.Wrote }
                .map { it.ordinal }
                .toSet()
        assertEquals(
            recorded.lost,
            run.client.actions
                .filterIsInstance<EndAction.Wrote>()
                .count { it.ordinal !in read },
            "every datagram the link lost, and no other, is one the server never read",
        )
        return run
    }

    /** The run of kept recording [name], made before the core recorded its driver's actions ([keptRecordingRun]). */
    private fun keptRun(name: String): RecordedRun {
        val client = keptRecording("$name.client.trace")
        val server = keptRecording("$name.server.trace")
        recordings = Recorded(client, server, 1)
        return keptRecordingRun(name, client, server)
    }

    private fun convert(
        client: List<TraceEvent>,
        server: List<TraceEvent>,
    ) = RecordingToRun.convert(
        name = "core client and core server over a lossy link",
        alpn = coreTestOptions.applicationProtocols.single().name,
        client = client,
        server = server,
        clientTransport = TransportSetup(idleTimeout = CORE_TEST_IDLE),
        serverTransport = TransportSetup(idleTimeout = CORE_TEST_IDLE),
    )

    /**
     * A client's close is sent after the last datagram the link had counted when close() returned: a recording without
     * the client's closing state has not got the close yet, whatever datagrams it holds (CI JDK 17 / JNI: the server
     * closed on the 39-byte acknowledgement before the 38-byte close arrived).
     */
    @Test
    fun aClientRecordingHasItsCloseOnlyOnceItRecordsClosing() {
        val ack = TraceEvent.DgramOut(1.milliseconds, 39.bytes, null, "aa")
        val close = TraceEvent.DgramOut(2.milliseconds, 38.bytes, null, "bb")
        val closing = TraceEvent.State(3.milliseconds, "com.ditchoom.quic.quiche.core.edge.ConnectionPhase.Closed", "local: NoError (0x0)")
        assertIs<RecordedClose.NotYet>(RecordedClose.of(listOf(ack)), "only an acknowledgement is recorded")
        assertIs<RecordedClose.NotYet>(RecordedClose.of(listOf(ack, close)), "the close is recorded before the state")
        assertEquals("bb", assertIs<RecordedClose.Sent>(RecordedClose.of(listOf(ack, close, closing))).hex)
    }

    /**
     * Who closed is told by what happened between the asking and the close's datagram, not by which datagram the recording holds last: datagrams of
     * the peer's that were on their way are read after the close went out and before the end's state is recorded.
     */
    @Test
    fun anEndClosedItselfOnceItsCloseWentWhateverItReadBeforeItRecordedSo() {
        val asked = TraceEvent.CloseAsked(1.milliseconds, "Transport", 0L)
        val close = TraceEvent.DgramOut(2.milliseconds, 2.bytes, null, "aabb")
        val late = TraceEvent.DgramIn(3.milliseconds, 2.bytes, null, "ccdd")
        val state = TraceEvent.State(4.milliseconds, "com.ditchoom.quic.quiche.core.edge.ConnectionPhase.Closed", "local: NoError (0x0)")

        fun endOf(vararg recording: TraceEvent): RecordedEnding =
            assertIs<RecordingToRun.Converted.Run>(RecordingToRun.convert("closing", "h3", recording.toList(), emptyList())).run.client.end
        assertEquals(RecordedEnding.ClosedLocally, endOf(asked, close, state))
        assertEquals(RecordedEnding.ClosedLocally, endOf(asked, close, late, state), "a datagram read after the close went out")
        assertEquals(RecordedEnding.ClosedByPeer, endOf(asked, late, state), "nothing was written: the peer's close came first")
        assertEquals(RecordedEnding.ClosedByPeer, endOf(close, late, state), "a recording without the asking")
    }

    /** A recording holding a datagram whose bytes were overwritten converts to that typed condition, naming the record. */
    @Test
    fun aRecordingWithAnOverwrittenPayloadConvertsToThatConditionNotARun() {
        val sent = TraceEvent.DgramOut(1.milliseconds, 2.bytes, null, "aabb")
        val arrived = TraceEvent.DgramIn(2.milliseconds, 2.bytes, null, "aabb")
        val gone = TraceEvent.DgramOverwritten(3.milliseconds, TraceDirection.In, 1200.bytes, null)
        val overwritten =
            assertIs<RecordingToRun.Converted.PayloadOverwritten>(
                RecordingToRun.convert("overwritten", "h3", listOf(sent), listOf(arrived, gone)),
            )
        assertEquals(QuicRole.Server, overwritten.role)
        assertEquals(gone, overwritten.record)
    }

    /** A recording whose sink fell behind says so in itself, and is no run: its datagrams would replay as a peer that never sent them. */
    @Test
    fun aRecordingThatLostEventsConvertsToThatConditionNotARun() {
        val sent = TraceEvent.DgramOut(1.milliseconds, 2.bytes, null, "aabb")
        val arrived = TraceEvent.DgramIn(2.milliseconds, 2.bytes, null, "aabb")
        val gap = TraceEvent.Drop(3.milliseconds, Losses.OVERFLOW_TYPE, "7 trace event(s) dropped")
        val lost = assertIs<RecordingToRun.Converted.EventsLost>(RecordingToRun.convert("lost", "h3", listOf(sent, gap), listOf(arrived)))
        assertEquals(QuicRole.Client, lost.role)
        assertEquals(gap, lost.record)
        val overwritten = TraceEvent.Drop(3.milliseconds, FLIGHT_RING_TYPE, "the flight ring holds the last 8 of 9 records")
        assertIs<RecordingToRun.Converted.EventsLost>(RecordingToRun.convert("lost", "h3", listOf(sent, overwritten), listOf(arrived)))
        val refused = TraceEvent.Drop(3.milliseconds, "a packet the path dropped", "one datagram")
        assertIs<RecordingToRun.Converted.Run>(
            RecordingToRun.convert("dropped", "h3", listOf(sent, refused), listOf(arrived)),
            "a datagram the network dropped is part of a whole recording",
        )
    }

    /** The oldest events go first, so an overflow can lose the edition: the recording then begins with the gap, and no rule places its passes. */
    @Test
    fun aRecordingWhoseEditionWasLostIsLostEventsNotOnePlayedByRule() {
        val gap = TraceEvent.Drop(1.milliseconds, Losses.OVERFLOW_TYPE, "2 trace event(s) dropped")
        val sent = TraceEvent.DgramOut(2.milliseconds, 2.bytes, null, "aabb")
        val pass = TraceEvent.Pass(2.milliseconds, 1, "All")
        val arrived = TraceEvent.DgramIn(3.milliseconds, 2.bytes, null, "aabb")
        val newer = TraceEvent.parse("v1 4 TIDE_TURNED 7")
        val lost =
            assertIs<RecordingToRun.Converted.EventsLost>(
                RecordingToRun.convert("evicted", "h3", listOf(gap, sent, pass, newer), listOf(arrived)),
                "the gap is told before anything else the recording holds",
            )
        assertEquals(gap, lost.record)
    }

    /** A recording that says it is not whole, or that a newer recorder wrote, is no run either, and the condition names the line. */
    @Test
    fun aRecordingWithoutItsClaimOrWithLinesOfANewerRecorderIsNoRun() {
        val sent = TraceEvent.DgramOut(1.milliseconds, 2.bytes, null, "aabb")
        val arrived = TraceEvent.DgramIn(2.milliseconds, 2.bytes, null, "aabb")
        val edition = TraceEvent.DriverCall(0.milliseconds, DriverCall.Edition.name, 0, RECORDING_EDITION, 0L)
        val ended = TraceEvent.DriverCall(3.milliseconds, DriverCall.Edition.name, 0, CLAIM_ENDED, MORE_PATHS)
        val convert = { last: TraceEvent -> RecordingToRun.convert("newer", "h3", listOf(sent), listOf(edition, arrived, last)) }
        assertEquals(ended, assertIs<RecordingToRun.Converted.ClaimEnded>(convert(ended)).record)
        for (newer in listOf(TraceEvent.parse("v1 3 TIDE_TURNED 7"), TraceEvent.DriverCall(3.milliseconds, "TideTurned", 0, 7L, 0L))) {
            val notUnderstood = assertIs<RecordingToRun.Converted.NotUnderstood>(convert(newer))
            assertEquals(newer, notUnderstood.record)
            assertEquals(QuicRole.Server, notUnderstood.role)
        }
    }

    /** Replays [run] twice and holds the replay to the recording: both ends followed whole, ended as recorded, identical. */
    private suspend fun assertFollowedWholeTwice(run: RecordedRun): RunReplayReport {
        val first = replayRecording(jvmMigrationSimEnv(jvmSimSkips()), run)
        val second = replayRecording(jvmMigrationSimEnv(jvmSimSkips()), run)
        assertEquals(RunCourse.FollowedRecording, first.course, "the replay follows both recordings to their ends\n${first.describe()}")
        assertEquals(QuichePairByHand.Ending.ClosedLocally, first.client.ending, "the client closed, as recorded\n${first.describe()}")
        assertEquals(
            PAYLOAD,
            first.server.read
                .single()
                .bytes,
            "the server read the whole payload\n${first.describe()}",
        )
        assertEquals(
            PAYLOAD,
            first.client.read
                .single()
                .bytes,
            "the client read the whole echo\n${first.describe()}",
        )
        assertEquals(first.describe(), second.describe(), "the same run replays the same way")
        return first
    }

    @Test
    fun aLossyCoreToCoreRunIsFollowedWholeByItsReplayTwice() =
        replayTest("aLossyCoreToCoreRunIsFollowedWholeByItsReplayTwice") {
            assertFollowedWholeTwice(runOf(recordAnEcho()))
        }

    /**
     * A slow host: the client takes [SLOW] over each datagram it receives before it can answer, as a loaded runner's
     * did (CI: 26 ms between a turn's start and quiche writing). The replay's client reads and writes at its recorded
     * times, so every timer quiche arms from those packets falls due when the recording's did.
     */
    @Test
    fun aRunWhoseClientWasSlowToAnswerIsFollowedWholeByItsReplayTwice() =
        replayTest("aRunWhoseClientWasSlowToAnswerIsFollowedWholeByItsReplayTwice") {
            assertFollowedWholeTwice(runOf(recordAnEcho(ClientHost.SlowToAnswer)))
        }

    /**
     * A slow host: the client reaches quiche [SLOW] after each socket read. quiche measures its round trips to when it
     * read the server's datagrams, which is when the recording has them read.
     */
    @Test
    fun aRunWhoseClientWasSlowToReadIsFollowedWholeByItsReplayTwice() =
        replayTest("aRunWhoseClientWasSlowToReadIsFollowedWholeByItsReplayTwice") {
            assertFollowedWholeTwice(runOf(recordAnEcho(ClientHost.SlowToRead)))
        }

    /** A loaded host wakes [LATE] after each timer falls due: its recording says when each ran, and the replay runs them then. */
    @Test
    fun aRunWhoseClientWokeLateForItsTimersIsFollowedWholeByItsReplayTwice() =
        replayTest("aRunWhoseClientWokeLateForItsTimersIsFollowedWholeByItsReplayTwice") {
            assertFollowedWholeTwice(runOf(recordAnEcho(ClientHost.LateForTimers)))
        }

    /**
     * A host whose first send call reaches quiche [ENTRY] after it read its clock for the write, as a cold FFM downcall
     * does: the Initial is recorded when quiche stamped it, and the replay's client writes it then.
     */
    @Test
    fun aRunWhoseClientWasColdToSendIsFollowedWholeByItsReplayTwice() =
        replayTest("aRunWhoseClientWasColdToSendIsFollowedWholeByItsReplayTwice") {
            assertFollowedWholeTwice(runOf(recordAnEcho(ClientHost.ColdToSend)))
        }

    /** A host that confirmed its handshake only after its probe fell due, and ran the probe when its loop next ran. */
    @Test
    fun aRunWhoseClientRanAnOverdueTimerOnlyAfterItsNextStallIsFollowedWholeByItsReplayTwice() =
        replayTest("aRunWhoseClientRanAnOverdueTimerOnlyAfterItsNextStallIsFollowedWholeByItsReplayTwice") {
            assertFollowedWholeTwice(runOf(recordAnEcho(ClientHost.StalledAroundConfirmation)))
        }

    /**
     * A host that took [SETUP] between making the trace's recorder and making its connection, as a Windows runner took
     * 35 ms: the datagrams and the states its recording holds count from one origin, so its close is recorded as closing
     * before its linger repeats it.
     */
    @Test
    fun aRunWhoseClientWasSlowToSetUpIsFollowedWholeByItsReplayTwice() =
        replayTest("aRunWhoseClientWasSlowToSetUpIsFollowedWholeByItsReplayTwice") {
            val recorded = recordAnEcho(ClientHost.SlowToSetUp)
            val finished =
                recorded.client
                    .filterIsInstance<TraceEvent.DgramOut>()
                    .last { carriesInitial(it.payloadHex) }
                    .at
            val established =
                recorded.client
                    .filterIsInstance<TraceEvent.State>()
                    .first { it.name.endsWith(".Established") }
                    .at
            assertTrue(
                established >= finished && established - finished < SETUP,
                "the client recorded itself established at $established, after its handshake's last datagram at $finished",
            )
            assertFollowedWholeTwice(runOf(recorded))
        }

    /**
     * Retires `writeWhenCaptured`. A host that stalled [LATE] between running quiche's timeout and writing the probe it made
     * recorded the firing, then the probe when quiche wrote it: its pass is in its recording, so the replay's client
     * writes the probe at the recorded write, not at the firing (CI macOS JDK 25 FFM: a timer recorded at 55.90 ms, its
     * probe at 70.71 ms, the old replay's probe at 55.81 ms). Where libquiche reads its own clock (Apple, Windows) it
     * wrote the probe [LATE] after the firing; where the loop pins it to the pass's instant (Linux, Android), the stall is
     * inside that instant, and quiche wrote the probe at the firing (CI Linux, all four quiche JVM legs: both at 33.31 ms).
     */
    @Test
    fun aProbeIsWrittenWhereItsPassWroteItNotWhereItsTimerRan() =
        replayTest("aProbeIsWrittenWhereItsPassWroteItNotWhereItsTimerRan") {
            val echo = echo(ClientHost.SlowAfterItsTimer)
            val run = runOf(echo.recorded)
            val actions = run.client.actions
            val fired = actions.indexOfFirst { it is EndAction.TimerRan }
            val probe = actions.drop(fired).filterIsInstance<EndAction.Wrote>().first()
            val after = probe.at - actions[fired].at
            when (echo.clientTurn) {
                is TurnTime.Live ->
                    assertTrue(
                        after >= LATE,
                        "the probe left at ${probe.at}, $after after its timer ran at ${actions[fired].at}, not $LATE",
                    )
                is TurnTime.Held ->
                    assertEquals(Duration.ZERO, after, "a held turn's probe left at ${probe.at}, its timer ran at ${actions[fired].at}")
            }
            val report = assertFollowedWholeTwice(run)
            assertEquals(
                probe.at,
                report.client.wrote
                    .single { it.ordinal == probe.ordinal }
                    .at,
                "the replay wrote the probe when the client did",
            )
        }

    /** A host stalled past its next probe: the answer to its first made the next unnecessary, and it never ran that timer. */
    @Test
    fun aRunWhoseClientStalledPastItsNextProbeIsFollowedWholeByItsReplayTwice() =
        replayTest("aRunWhoseClientStalledPastItsNextProbeIsFollowedWholeByItsReplayTwice") {
            assertFollowedWholeTwice(runOf(recordAnEcho(ClientHost.StalledPastItsNextProbe)))
        }

    /**
     * A server that read the client's close [CLOSE_READ_LATE] late: its recording reads the close then, on its own clock,
     * and the replay's server, closed by its peer, ends there; the client ended at its own close (CI FFM, slow to read:
     * the close read 259 ms after it left, the old replay's "end: replay Open, capture ClosedByUs").
     */
    @Test
    fun aCloseReadLateIsTheServersEndWhenItReadIt() =
        replayTest("aCloseReadLateIsTheServersEndWhenItReadIt") {
            val recorded = recordAnEcho()
            val close = (RecordedClose.of(recorded.client) as RecordedClose.Sent).hex
            val read = recorded.server.indexOfFirst { it is TraceEvent.DgramIn && it.payloadHex == close }
            assertTrue(read >= 0, "the server read the client's close")
            val arrived = recorded.server[read] as TraceEvent.DgramIn
            val closed =
                recorded.server
                    .drop(read)
                    .filterIsInstance<TraceEvent.State>()
                    .first { it.name.endsWith(".Closed") }
            // Read late, and closed on reading it: what the server did after it closed is its linger's.
            val late =
                recorded.server.take(read) +
                    TraceEvent.DgramIn(
                        at = arrived.at + CLOSE_READ_LATE,
                        len = arrived.len,
                        path = arrived.path,
                        payloadHex = arrived.payloadHex,
                    ) +
                    TraceEvent.State(at = closed.at + CLOSE_READ_LATE, name = closed.name, detail = closed.detail)
            val report = assertFollowedWholeTwice(runOf(recorded, server = late))
            assertEquals(QuichePairByHand.Ending.ClosedByPeer, report.server.ending, report.describe())
        }

    /**
     * Retires the modelled peer (`answer`, its held input, its brought-forward retransmissions). The kept recording's
     * server answered the client's probes late and resent on its own timers; the replay's server is quiche, put through
     * its own recording, so it writes every datagram it wrote, when it wrote it, after the reads it had made, and the
     * acknowledgement delays it reports are its own (CI Linux JDK 25 FFM: the modelled peer answered on arrival, reported
     * no delay, and the client's probe fell due 1.49 ms past the recorded firing).
     */
    @Test
    fun theServerWritesWhatItsRecordingWroteWhenItWroteIt() =
        replayTest("theServerWritesWhatItsRecordingWroteWhenItWroteIt") {
            val run = keptRun("loss-found-on-a-late-ack")
            val recorded = run.server.actions.filterIsInstance<EndAction.Wrote>()
            val replayed = assertFollowedWholeTwice(run).server.wrote
            assertEquals(recorded.map { it.ordinal to it.shape }, replayed.map { it.ordinal to it.shape })
            assertEquals(recorded.map { it.at }, replayed.map { it.at }, "each at the server's recorded time")
        }

    /**
     * Retires the timers run as recorded or brought forward (`OurTimers.AsRecorded`, `bringTimerForward`, `TimerMissed`).
     * Each end runs quiche's timeout once at each firing it recorded, and at no other time: a host late for its timers
     * ran them late, and its replay runs them when it did. A recorded firing a replay's quiche falls due a hair after
     * (macOS JDK 21 FFM: 2.0 ms, an RTT sample 72 µs past RFC 9002 §5.3's edge for taking off the peer's ACK delay) runs
     * at its due time, and the report names the slip.
     */
    @Test
    fun eachEndRunsItsTimeoutOncePerRecordedFiringAndNeverOtherwise() =
        replayTest("eachEndRunsItsTimeoutOncePerRecordedFiringAndNeverOtherwise") {
            val run = runOf(recordAnEcho(ClientHost.LateForTimers))
            assertTrue(run.client.actions.any { it is EndAction.TimerRan }, "the client ran a timer")
            val report = assertFollowedWholeTwice(run)
            for ((end, recorded) in listOf(report.client to run.client, report.server to run.server)) {
                assertEquals(recorded.actions.count { it is EndAction.TimerRan }, end.timers, "${end.role}\n${report.describe()}")
            }
            val slipped = assertFollowedWholeTwice(keptRun("timer-fired-before-replay-due"))
            val slip = slipped.client.slips.single()
            assertTrue(slip.ranAt - slip.recorded in Duration.ZERO..3.milliseconds, slipped.describe())
            assertTrue("timer recorded at ${slip.recorded} ran at ${slip.ranAt}" in slipped.describe(), slipped.describe())
        }

    /**
     * Retires `writeOf`, the test's guess of where the application wrote. The client's recording holds the write as quiche
     * took it, before the pass that carried it, and the replay hands it over there.
     */
    @Test
    fun theApplicationsWriteIsReplayedWhereItsDriverHandedItToQuiche() =
        replayTest("theApplicationsWriteIsReplayedWhereItsDriverHandedItToQuiche") {
            val recorded = recordAnEcho()
            assertTrue(
                recorded.client.any { it is TraceEvent.StreamWrite && it.offered == PAYLOAD && it.taken == PAYLOAD && it.end == "More" },
                "the client recorded its write",
            )
            val run = runOf(recorded)
            assertTheWritesPassCarriesIt(run)
            assertFollowedWholeTwice(run)
        }

    /**
     * A kept CI recording (macOS JDK 21 JNI, slow to write) whose client's Handshake PTO fell due in the pass that took its
     * write: that pass's first datagram is the Handshake probe alone, and its second carries the write beside it
     * (`0071-client-handshake-probes.patch`).
     */
    @Test
    fun aWriteTakenInAHandshakeProbesPassIsCarriedByThatPass() =
        replayTest("aWriteTakenInAHandshakeProbesPassIsCarriedByThatPass") {
            val run = runOf(Recorded(keptRecording("$PTO_PASS.client.trace"), keptRecording("$PTO_PASS.server.trace"), 1))
            val pass = assertTheWritesPassCarriesIt(run)
            assertTrue(run.client.actions.any { it is EndAction.TimerRan }, "the client ran its timeout")
            assertEquals(listOf(PacketKind.Handshake), pass.first().shape, "the pass's first datagram is the probe alone")
            assertFollowedWholeTwice(run)
        }

    /**
     * Asserts that a datagram of the client's pass that took the application's write, up to that pass's end, carries the
     * write ([carriesPayload]'s rule: no handshake datagram does): the recording holds the write where the driver handed it
     * to quiche. That pass may write a probe first, when a timeout fell due in it. Answers the pass's datagrams.
     */
    private fun assertTheWritesPassCarriesIt(run: RecordedRun): List<EndAction.Wrote> {
        val actions = run.client.actions
        val write = actions.indexOfFirst { it is EndAction.StreamWritten && it.offered == PAYLOAD }
        assertTrue(write >= 0, "the client's run holds its write")
        val pass =
            actions
                .drop(write + 1)
                .takeWhile { it !is EndAction.Drained }
                .filterIsInstance<EndAction.Wrote>()
        assertTrue(
            pass.any { PacketKind.OneRtt in it.shape && PacketKind.Initial !in it.shape && it.length >= DATA },
            "a datagram of the pass that took the write carried it: $pass",
        )
        return pass
    }

    /**
     * Kept recordings of clients that never ran quiche's timeout: each read the server's next datagrams late, and what
     * it read made the probe it was owed unnecessary (CI: "our datagram 4 [OneRtt] is one more than the capture holds").
     */
    @Test
    fun aClientThatRanNoTimerIsReplayedRunningNone() =
        replayTest("aClientThatRanNoTimerIsReplayedRunningNone") {
            for (kept in listOf("no-timer-run-one-rtt", "no-timer-run-handshake", "no-timer-run-handshake-then-late-ack")) {
                val run = keptRun(kept)
                assertTrue(run.client.actions.none { it is EndAction.TimerRan }, "$kept: the recorded client ran no timer")
                assertEquals(0, assertFollowedWholeTwice(run).client.timers)
            }
        }

    /**
     * A kept recording whose client read the server's datagram and sent its acknowledgement in one turn, both stamped
     * with that turn's one clock reading: the recording's order, read before written, is the replay's.
     */
    @Test
    fun anAnswerSentInTheTurnThatReadItsDatagramIsReplayedAfterThatDatagram() =
        replayTest("anAnswerSentInTheTurnThatReadItsDatagramIsReplayedAfterThatDatagram") {
            val client = keptRecording("same-turn-answer.client.trace")
            val read = client.filterIsInstance<TraceEvent.DgramIn>()
            assertTrue(
                client.filterIsInstance<TraceEvent.DgramOut>().any { out -> read.any { it.at == out.at } },
                "the recording holds a datagram read and one sent at the same instant",
            )
            assertFollowedWholeTwice(keptRun("same-turn-answer"))
        }

    /**
     * A kept CI recording (Windows JDK 21 JNI, slow to answer) whose client ran quiche's timeout at 200.92 ms and, in that
     * turn, read the server's datagram 55 µs later, then wrote the probe 16.5 ms after: run, read, then write, in the
     * recording's order.
     */
    @Test
    fun aDatagramReadInItsTimersTurnIsTakenBeforeTheProbeIsWritten() =
        replayTest("aDatagramReadInItsTimersTurnIsTakenBeforeTheProbeIsWritten") {
            val client = keptRecording("timer-then-read-in-one-turn.client.trace")
            val fired = client.filterIsInstance<TraceEvent.TimerFired>().single().at
            val read = client.filterIsInstance<TraceEvent.DgramIn>().first { it.at >= fired }.at
            assertTrue(
                client.filterIsInstance<TraceEvent.DgramOut>().none { it.at in fired..read },
                "the recorded client wrote nothing between its timeout at $fired and its read at $read",
            )
            assertFollowedWholeTwice(keptRun("timer-then-read-in-one-turn"))
        }

    /**
     * A kept live recording (JVM, a core client and a core server over a simulated path) whose client never read the
     * server's first flight: it sent two Initial probes at its first PTO, so its handshake took four datagrams, and the
     * link lost the fourth, which finished it, and the two Handshake probes after it. The payload left 22 ms later on its
     * own, written then, not with the handshake's last datagram. The client's next Handshake PTO sends the probe with a copy
     * of the request behind it, then the copy alone ([QuichePatchHandshakeTests]); the recording follows to its end, past it.
     */
    @Test
    fun aWriteAfterAHandshakeOfFourDatagramsIsReplayedAfterTheHandshakesLast() =
        replayTest("aWriteAfterAHandshakeOfFourDatagramsIsReplayedAfterTheHandshakesLast") {
            val client = keptRecording("handshake-flight-lost-initial-retransmitted.client.trace")
            assertEquals(
                4,
                client.filterIsInstance<TraceEvent.DgramOut>().count { carriesInitial(it.payloadHex) },
                "the recorded client sent its Initial three times, then finished the handshake",
            )
            // The link lost the finishing datagram and the two Handshake probes the client sent before its write.
            assertFollowedWholeTwice(
                runOf(Recorded(client, keptRecording("handshake-flight-lost-initial-retransmitted.server.trace"), 3)),
            )
        }

    private fun keptRecording(name: String): List<TraceEvent> =
        TraceEvent.parseAll(
            assertNotNull(this::class.java.classLoader.getResource("replay-recordings/$name"), "no kept recording $name").readText(),
        )

    /** Whether a call has reached quiche yet. */
    private enum class Calls { Cold, Warm }

    /** quiche that the first send call reaches [ENTRY] after it was made. */
    private class ColdToSend(
        private val real: QuicheApi,
    ) : QuicheApi by real {
        private var calls = Calls.Cold

        override fun connSend(
            conn: QuicheConn,
            buf: Long,
            bufLen: Int,
            sendInfo: QuicheSendInfo,
        ): Int {
            if (calls ==
                Calls.Cold
            ) {
                holdingALoopOnPurpose(
                    "the replayed stall is a real block on the loop, the thing under test",
                ) { Thread.sleep(ENTRY.inWholeMilliseconds) }
            }
            calls = Calls.Warm
            return real.connSend(conn, buf, bufLen, sendInfo)
        }
    }

    /**
     * quiche whose every timer the host is asked to run [LATE] after it falls due; once it has fallen due, the host
     * sees it due, and runs quiche's timeout.
     */
    private class LateForTimers(
        private val real: QuicheApi,
    ) : QuicheApi by real {
        override fun connTimeoutNanos(conn: QuicheConn): Long =
            when (val wait = real.connTimeoutNanos(conn)) {
                NO_TIMEOUT_NANOS, FALLEN_DUE -> wait
                else -> wait + LATE.inWholeNanoseconds
            }
    }

    /** quiche that holds its thread for [LATE] after each timeout it runs. */
    private class SlowAfterItsTimer(
        private val real: QuicheApi,
    ) : QuicheApi by real {
        override fun connOnTimeout(conn: QuicheConn) {
            real.connOnTimeout(conn)
            holdingALoopOnPurpose(
                "the replayed stall is a real block on the loop, the thing under test",
            ) { Thread.sleep(LATE.inWholeMilliseconds) }
        }
    }

    /** quiche that takes [SETUP] to make a connection. */
    private class SlowToSetUp(
        private val real: QuicheApi,
    ) : QuicheApi by real {
        override fun connect(
            serverNameAddr: Long,
            serverNameLen: Int,
            scidAddr: Long,
            scidLen: Int,
            localAddr: Long,
            localAddrLen: Int,
            peerAddr: Long,
            peerAddrLen: Int,
            config: QuicheConfig,
        ): QuicheConn {
            holdingALoopOnPurpose(
                "the replayed stall is a real block on the loop, the thing under test",
            ) { Thread.sleep(SETUP.inWholeMilliseconds) }
            return real.connect(serverNameAddr, serverNameLen, scidAddr, scidLen, localAddr, localAddrLen, peerAddr, peerAddrLen, config)
        }
    }

    /** How long quiche said the client lingers after its close; zero until it has. */
    private class LingerTold {
        @Volatile var length = Duration.ZERO
    }

    /** quiche that tells [told] the wait it answers while it drains: the client lingers for as long. */
    private class TellsItsLinger(
        private val real: QuicheApi,
        private val told: LingerTold,
    ) : QuicheApi by real {
        override fun connTimeoutNanos(conn: QuicheConn): Long =
            real.connTimeoutNanos(conn).also {
                if (told.length == Duration.ZERO && it != NO_TIMEOUT_NANOS && real.connIsDraining(conn)) told.length = it.nanoseconds
            }
    }

    /** quiche that, after each datagram it reads, holds its thread for [SLOW]: the host's work before quiche answers. */
    private class SlowToAnswer(
        private val real: QuicheApi,
    ) : QuicheApi by real {
        override fun connRecv(
            conn: QuicheConn,
            buf: Long,
            bufLen: Int,
            recvInfo: QuicheRecvInfo,
        ): Int =
            real.connRecv(conn, buf, bufLen, recvInfo).also {
                holdingALoopOnPurpose(
                    "the replayed stall is a real block on the loop, the thing under test",
                ) { Thread.sleep(SLOW.inWholeMilliseconds) }
            }
    }

    /**
     * The walk failure class: the client's four-tuple changes mid-connection. Both recordings say so (the client's
     * address is another one from its first data datagram on); a datagram is the other end's by its bytes, not its
     * address, and the replay follows both ends whole.
     */
    @Test
    fun aRunWhoseClientChangedFourTupleMidConnectionIsFollowedWholeByItsReplayTwice() =
        replayTest("aRunWhoseClientChangedFourTupleMidConnectionIsFollowedWholeByItsReplayTwice") {
            val recorded = recordAnEcho()
            val changedAt = recorded.client.first { it is TraceEvent.StreamWrite }.at
            val moved = TracePath(family = IpFamily.V4, port = MOVED_PORT, hi = 0, lo = MOVED_ADDRESS)

            fun List<TraceEvent>.movedAfter(at: Duration): List<TraceEvent> =
                map {
                    when {
                        it is TraceEvent.DgramOut && it.at >= at ->
                            TraceEvent.DgramOut(
                                at = it.at,
                                len = it.len,
                                path = moved,
                                payloadHex = it.payloadHex,
                            )
                        it is TraceEvent.DgramIn && it.at >= at ->
                            TraceEvent.DgramIn(
                                at = it.at,
                                len = it.len,
                                path = moved,
                                payloadHex = it.payloadHex,
                            )
                        else -> it
                    }
                }
            val client = recorded.client.movedAfter(changedAt)
            val server =
                recorded.server.movedAfter(
                    recorded.server
                        .filterIsInstance<TraceEvent.State>()
                        .first { it.name.endsWith(".Established") }
                        .at,
                )
            assertTrue(
                client
                    .filterIsInstance<TraceEvent.DgramOut>()
                    .map { it.path }
                    .distinct()
                    .size > 1,
                "the client's path changed",
            )
            assertFollowedWholeTwice(runOf(recorded, client, server))
        }

    /**
     * A client that closed lingers (RFC 9000 §10.2.1): a datagram the server sent late reaches it, and it answers with
     * its CONNECTION_CLOSE again, byte for byte, which the server, already gone, never records. Each end's run is its
     * connection's alone, cut where it recorded closing, so the linger's datagrams change nothing in it.
     */
    @Test
    fun whatAClosedClientSentAndReceivedWhileLingeringIsNotInItsRun() =
        replayTest("whatAClosedClientSentAndReceivedWhileLingeringIsNotInItsRun") {
            val recorded = recordAnEcho()
            val closedAt =
                recorded.client
                    .filterIsInstance<TraceEvent.State>()
                    .first { it.name.endsWith(".Closed") && it.detail?.startsWith("local") == true }
                    .at
            val close = recorded.client.filterIsInstance<TraceEvent.DgramOut>().last { it.at <= closedAt }
            val late = recorded.server.filterIsInstance<TraceEvent.DgramOut>().last()
            val serverEnd = recorded.server.maxOf { it.at }
            val clientEnd = recorded.client.maxOf { it.at }
            val lingered =
                recorded.client +
                    listOf(
                        TraceEvent.DgramIn(clientEnd + LINGER_STEP, late.len, late.path, late.payloadHex),
                        TraceEvent.DgramOut(
                            at = clientEnd + LINGER_STEP,
                            len = close.len,
                            path = close.path,
                            payloadHex = close.payloadHex,
                        ),
                    )
            val without = runOf(recorded)
            val with =
                runOf(
                    recorded,
                    lingered,
                    recorded.server +
                        TraceEvent.DgramOut(
                            at = serverEnd + LINGER_STEP,
                            len = late.len,
                            path = late.path,
                            payloadHex = late.payloadHex,
                        ),
                )
            assertEquals(without.client.actions, with.client.actions, "the linger's datagrams are not the client connection's")
            assertEquals(without.server.actions, with.server.actions, "nor is what the server sent after it closed")
            assertFollowedWholeTwice(with)
        }

    private companion object {
        /** A datagram this long carries the payload; acknowledgements are far shorter, and the handshake's come first. */
        const val DATA = 500
        const val PAYLOAD = 600

        /** The kept recording of [aWriteTakenInAHandshakeProbesPassIsCarriedByThatPass]. */
        const val PTO_PASS = "write-in-a-handshake-pto-pass"

        const val NANOS_PER_MILLI = 1_000_000L

        fun hexOf(
            bytes: NativeBytes,
            offset: Int,
            length: Int,
        ): String = (offset until offset + length).joinToString("") { "%02x".format(bytes.byteAt(it)) }

        /**
         * Whether the client's datagram [hex] carries the payload: at least [DATA] long and no Initial in it. Every datagram
         * of the client's handshake carries an Initial, however many it sent: two, or three when it sent its first again.
         */
        fun carriesPayload(hex: String): Boolean = hex.length / 2 >= DATA && !carriesInitial(hex)

        /** Whether the datagram [hex] coalesces an Initial packet: the client's do until its handshake is finished. */
        fun carriesInitial(hex: String): Boolean =
            packetSpans(ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(HEX).toByte() })
                .any { it.kind == PacketKind.Initial }

        const val HEX = 16

        const val MOVED_PORT = 40_000
        const val MOVED_ADDRESS = 0x7f000002L
        val LINGER_STEP = 100.milliseconds

        /** Far past any timer of the server's: its close is read long after it left. */
        val CLOSE_READ_LATE = 300.milliseconds

        /** A loaded host's work over a datagram: far more than quiche's own clock readings differ from the loop's. */
        val SLOW = 15.milliseconds

        /** A loaded host's lateness for its timers and its writes. */
        val LATE = 20.milliseconds

        /**
         * Longer than the close's linger takes to repeat it twice, and than a loaded host takes from the handshake's last
         * datagram to its established state, so a recording whose states were off by it can never pass the bound.
         */
        val SETUP = 1.seconds

        /** A cold first downcall's delay, trebled from a first round trip into its probe. */
        val ENTRY = 3.milliseconds

        /** quiche's wait for a timer that has fallen due. */
        const val FALLEN_DUE = 0L

        /** Longer than the probe for the lost payload takes to fall due on loopback (about 30 ms). */
        val PAST_THE_PROBE = 60.milliseconds

        /** Longer than the probe for the lost payload and the next one after it take to fall due on loopback (about 110 ms). */
        val PAST_THE_NEXT_PROBE = 200.milliseconds
        val BIG = FlightSize(records = 4096)
    }
}
