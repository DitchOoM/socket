@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.address.Host
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.conn.ArmedDeadline
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.FlightSize
import com.ditchoom.quic.quiche.core.conn.FlightTail
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.conn.QuicheWait
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.edge.CLIENT_FLIGHT
import com.ditchoom.quic.quiche.core.edge.ChosenCloseWork
import com.ditchoom.quic.quiche.core.edge.ConnectDeadline
import com.ditchoom.quic.quiche.core.edge.CoreClient
import com.ditchoom.quic.quiche.core.edge.CoreConnection
import com.ditchoom.quic.quiche.core.edge.CoreLoopsClosed
import com.ditchoom.quic.quiche.core.edge.EdgeEnd
import com.ditchoom.quic.quiche.core.edge.FlightDump
import com.ditchoom.quic.quiche.core.edge.InsideAnswer
import com.ditchoom.quic.quiche.core.edge.ReceivedBytes
import com.ditchoom.quic.quiche.core.edge.coreConnect
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.echoOver
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.edge.withEchoServer
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.CountsSeen
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import com.ditchoom.quic.quiche.core.observe.pendingTrails
import com.ditchoom.quic.quiche.core.observe.records
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.testing.LoopScheduling
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.LeftWrites
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.ResumeTrailEvents
import com.ditchoom.testkit.flight.captureNow
import com.ditchoom.testkit.flight.holdingALoopOnPurpose
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.trace.EndedLoop
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.LoopStop
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** Client connections that share loop threads: placement, byte-exact echoes, and the failure tiers on one loop. */
class SharedClientLoopTests {
    /** Against the core's own server: a 4.x server in this process would be what the 64,000 echoes measure. */
    @Test
    fun sixtyFourConnectionsOnTwoLoopsEachEchoAThousandTimesByteExact() =
        recordedBlocking(ResumeTrailEvents(TRAIL_EVENTS)) {
            skipOnMissingNativeLib(SharedClientLoopTests::class) {
                withCoreEchoServer(realClock) { server ->
                    val port = server.port
                    val loops = LoopSet(2, clock = realClock, stack = testNetStack, placing = LoopPlacing.Spread)
                    try {
                        val clients = withContext(Dispatchers.IO) { List(CONNECTIONS) { connect(port, loops) } }
                        val perLoop = clients.groupingBy { it.loop.name }.eachCount()
                        assertEquals(2, perLoop.size, "the connections spread over both loops: $perLoop")
                        assertTrue(perLoop.values.all { it == CONNECTIONS / 2 }, "an even spread: $perLoop")
                        val echoed = AtomicIntegerArray(CONNECTIONS)
                        val scheduled = LoopScheduling.snapshot()
                        val began = System.nanoTime()

                        fun stalled(window: Long): AssertionError {
                            // Where the echoes stood, and what the loops did, when none had advanced for a whole window.
                            val counts = (0 until CONNECTIONS).map { echoed.get(it) }
                            return AssertionError(
                                "no echo completed for $window s: echoes done per connection: min ${counts.min()}, max ${counts.max()}, " +
                                    "total ${counts.sum()} of ${CONNECTIONS * ECHOES} " +
                                    "after ${(System.nanoTime() - began) / NANOS_PER_SECOND} s; " +
                                    "loops ${loops.countsOfStarted().joinToString {
                                        "[${it.passes} passes took ${it.passNanos / NANOS_PER_MILLI} ms, " +
                                            "${it.waits} waits took ${it.waitNanos / NANOS_PER_MILLI} ms, ${it.datagramsIn} in, ${it.datagramsOut} out]"
                                    }}; scheduling ${LoopScheduling.since(scheduled)}",
                            )
                        }
                        // Bounded by progress, not by a total: this proves every echo byte-exact on shared loops, and a
                        // host's speed varies (the same run took 67 s and 131 s on API 29 emulators). A hang stops advancing.
                        val marks = EchoMarks(CONNECTIONS, began)
                        coroutineScope {
                            val watch =
                                launch(Dispatchers.Default + CoroutineName("silence-watch")) {
                                    var last = -1
                                    var ticks = 0L
                                    while (true) {
                                        delay(1.seconds)
                                        // One connection silent while the others advance: named now, before its idle
                                        // timeout ends it and takes with it where its echo stood.
                                        when (val silent = marks.silent(SILENT_NANOS, ECHOES, echoed)) {
                                            is Silence.None -> Unit
                                            is Silence.Of -> {
                                                val index = silent.index
                                                // Before the throw cancels every writer and reader: the coroutines as they stalled.
                                                captureNow("connection $index silent")
                                                throw marks.named(index, clients[index], echoed.get(index))
                                            }
                                        }
                                        if (++ticks % STALL_WINDOW_SECONDS != 0L) continue
                                        val total = (0 until CONNECTIONS).sumOf { echoed.get(it) }
                                        if (total == last) {
                                            captureNow("no echo for $STALL_WINDOW_SECONDS s")
                                            throw stalled(STALL_WINDOW_SECONDS)
                                        }
                                        last = total
                                    }
                                }
                            withContext(ECHO_DISPATCHER) {
                                clients
                                    .mapIndexed { index, client ->
                                        async(CoroutineName("writer-$index")) {
                                            val stream = client.connection.openStream()
                                            val payload = Random(index).nextBytes(PAYLOAD)
                                            while (echoed.get(index) < ECHOES) {
                                                val round = echoed.get(index)
                                                val back = marks.echo(index, stream, payload)
                                                assertContentEquals(payload, back, "connection $index echo $round")
                                                echoed.incrementAndGet(index)
                                                marks.advanced(index)
                                            }
                                        }
                                    }.awaitAll()
                            }
                            watch.cancel()
                        }
                        println(
                            "[shared client loops] ${CONNECTIONS * ECHOES} echoes took " +
                                "${(System.nanoTime() - began) / NANOS_PER_MILLI} ms; " +
                                "scheduling ${LoopScheduling.since(scheduled)}",
                        )
                        println(historyOf(clients))
                        // Together: each close waits out its closing period (three PTOs), which one after another
                        // took 4 s of the test on an API 29 emulator.
                        withContext(Dispatchers.Default) {
                            clients.map { async { it.connection.close(QuicError.NoError) } }.awaitAll()
                        }
                    } finally {
                        loops.close()
                    }
                }
            }
        }

    @Test
    fun aSocketThatFailsIsReplacedAndTheOthersOnTheLoopKeepEchoing() =
        recordedBlocking {
            skipOnMissingNativeLib(SharedClientLoopTests::class) {
                withEchoServer(realClock) { port ->
                    val loops = LoopSet(1, clock = realClock, stack = testNetStack)
                    try {
                        val planted = IllegalStateException("planted in receive")
                        val flaky = arrayOfNulls<FailingIo>(1)
                        val healthy = withContext(Dispatchers.IO) { List(3) { connect(port, loops) } }
                        val broken = withContext(Dispatchers.IO) { connect(port, loops) { FailingIo(it).also { io -> flaky[0] = io } } }
                        assertEquals(1, setOf(broken.loop.name).size)
                        val payload = Random(3).nextBytes(PAYLOAD)
                        val streams = (healthy + broken).map { it.connection.openStream() }
                        streams.forEach { assertContentEquals(payload, echoOver(it, payload)) }

                        flaky[0]!!.plant = planted
                        assertContentEquals(payload, withTimeout(10.seconds) { echoOver(streams.last(), payload) }, "over another socket")
                        assertTrue("SocketLost" in marksOf(broken), "its socket never failed: ${marksOf(broken)}")

                        repeat(ECHOES) { round ->
                            streams.forEach { assertContentEquals(payload, echoOver(it, payload), "healthy echo $round") }
                        }
                        assertSame(LoopLife.Alive, broken.loop.life.load(), "the loop itself did not fail")
                        (healthy + broken).forEach { it.connection.close(QuicError.NoError) }
                    } finally {
                        loops.close()
                    }
                }
            }
        }

    /** The poller refuses a closed socket: the one a replacement leaves is never given to it again, or the whole loop would end. */
    @Test
    fun aSocketClosedUnderItsConnectionIsReplacedAndTheOthersKeepEchoing() =
        recordedBlocking {
            skipOnMissingNativeLib(SharedClientLoopTests::class) {
                withEchoServer(realClock) { port ->
                    val loops = LoopSet(1, clock = realClock, stack = testNetStack)
                    try {
                        val doomed = arrayOfNulls<EndpointLinks>(1)
                        val healthy = withContext(Dispatchers.IO) { connect(port, loops) }
                        val broken = withContext(Dispatchers.IO) { connect(port, loops) { it.also { io -> doomed[0] = io } } }
                        val payload = Random(4).nextBytes(PAYLOAD)
                        val healthyStream = healthy.connection.openStream()
                        val brokenStream = broken.connection.openStream()
                        assertContentEquals(payload, echoOver(brokenStream, payload))

                        // The socket closes under its connection, on either stack.
                        doomed[0]!!.close()
                        try {
                            assertContentEquals(payload, withTimeout(10.seconds) { echoOver(brokenStream, payload) }, "over another socket")
                            assertTrue("SocketLost" in marksOf(broken), "its socket never failed: ${marksOf(broken)}")

                            repeat(
                                ECHOES,
                            ) { round -> assertContentEquals(payload, echoOver(healthyStream, payload), "healthy echo $round") }
                        } catch (failed: Throwable) {
                            // Where each side stood when it went wrong, so the next occurrence names its cause.
                            throw AssertionError(
                                "broken=${broken.connection.state.value} healthy=${healthy.connection.state.value} " +
                                    "loop=${broken.loop.life.load()} connectionsOnLoop=${broken.loop.connections.value()}",
                                failed,
                            )
                        }
                        healthy.connection.close(QuicError.NoError)
                        broken.connection.close(QuicError.NoError)
                    } finally {
                        loops.close()
                    }
                }
            }
        }

    @Test
    fun aLoopThatFailsEndsItsConnectionsOnlyAndTheOtherLoopKeepsEchoingAndIsReplaced() =
        recordedBlocking {
            skipOnMissingNativeLib(SharedClientLoopTests::class) {
                val served = CopyOnWriteArrayList<CoreConnection>()
                withEchoServer(realClock, onAccepted = { served += it }) { port ->
                    val loops = LoopSet(2, clock = realClock, stack = testNetStack, placing = LoopPlacing.Spread)
                    // The loop's Error is reported on its thread, not contained; on Android the default handler would
                    // end the test process, so the report is captured here.
                    val reported = java.util.concurrent.CompletableFuture<Throwable>()
                    val previous = Thread.getDefaultUncaughtExceptionHandler()
                    Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                        if (thread.name.startsWith(
                                LoopSet.THREAD_PREFIX,
                            )
                        ) {
                            reported.complete(error)
                        } else {
                            previous?.uncaughtException(thread, error)
                        }
                    }
                    try {
                        val planted = PlantedError()
                        val flaky = arrayOfNulls<FailingIo>(1)
                        val first = withContext(Dispatchers.IO) { connect(port, loops) { FailingIo(it).also { io -> flaky[0] = io } } }
                        val other = withContext(Dispatchers.IO) { connect(port, loops) }
                        val sameLoop = withContext(Dispatchers.IO) { connect(port, loops) }
                        val otherToo = withContext(Dispatchers.IO) { connect(port, loops) }
                        assertSame(first.loop, sameLoop.loop)
                        assertSame(other.loop, otherToo.loop)
                        val payload = Random(6).nextBytes(PAYLOAD)
                        val streams = listOf(first, sameLoop, other, otherToo).map { it.connection.openStream() }
                        streams.forEach { assertContentEquals(payload, echoOver(it, payload)) }

                        val inFlight =
                            async(Dispatchers.Default) {
                                assertFailsWith<QuicCloseException>("the neighbour's echoes end with the loop") {
                                    withTimeout(10.seconds) { while (true) echoOver(streams[1], payload) }
                                }
                            }
                        kotlinx.coroutines.delay(20)
                        flaky[0]!!.plant = planted
                        val failure = assertFailsWith<QuicCloseException> { withTimeout(10.seconds) { echoOver(streams[0], payload) } }
                        inFlight.await()
                        assertSame(planted, failure.cause, "the loop's failure is the cause")
                        assertSame(planted, reported.get(5, java.util.concurrent.TimeUnit.SECONDS), "reported on the loop's thread")
                        val stopped = assertIs<LoopLife.Stopped>(first.loop.life.load())
                        assertSame(planted, assertIs<LoopEnd.PassFailed>(stopped.end).failure, "the loop keeps why it stopped")

                        repeat(ECHOES) { round ->
                            assertContentEquals(payload, echoOver(streams[2], payload), "echo $round on the other loop")
                            assertContentEquals(payload, echoOver(streams[3], payload), "echo $round on the other loop")
                        }
                        assertSame(LoopLife.Alive, other.loop.life.load())

                        val replaced = withContext(Dispatchers.IO) { connect(port, loops) }
                        assertTrue(replaced.loop !== first.loop, "a connection is not placed on a stopped loop")
                        assertContentEquals(payload, echoOver(replaced.connection.openStream(), payload))
                        endWhatTheVanishedClientLeft(served)
                    } finally {
                        Thread.setDefaultUncaughtExceptionHandler(previous)
                        loops.close()
                    }
                }
            }
        }

    @Test
    fun aLoopWhosePassThrewFailsTheConnectPlacedOnItWithThatCauseAndIsReplaced() =
        recordedBlocking {
            skipOnMissingNativeLib(SharedClientLoopTests::class) {
                withEchoServer(realClock) { port -> passThrewFailsItsConnect(port) }
            }
        }

    /**
     * Forced order: a loop of another set stops while this test's evidence is kept, as an earlier test's closed set's
     * loop does when its stop lands after the next test began; the recording read is still this test's own loop's.
     */
    @Test
    fun aLoopOfAnotherSetThatStopsWhileEvidenceIsKeptIsNotReadAsThisTestsLoop() =
        recordedBlocking {
            skipOnMissingNativeLib(SharedClientLoopTests::class) {
                withEchoServer(realClock) { port ->
                    val earlier = LoopSet(1, clock = realClock, stack = testNetStack)
                    try {
                        withContext(Dispatchers.IO) { connect(port, earlier) }
                    } finally {
                        withTimeout(10.seconds) { earlier.stop().done.awaitAll() }
                    }
                    passThrewFailsItsConnect(port)
                }
            }
        }

    private suspend fun passThrewFailsItsConnect(port: Int) {
        val planted = IllegalStateException("planted in a pass")
        val starts =
            java.util.concurrent.atomic
                .AtomicInteger()
        val thrown = CompletableDeferred<String>()
        // The first loop's first pass throws, and the loop has stopped before its placement is answered: the
        // connect placed on it meets a loop that ended, as a connect does that races a pass's failure.
        val loops =
            LoopSet(1, clock = realClock, stack = testNetStack, starter = { loop, name ->
                val first = starts.getAndIncrement() == 0
                if (first) {
                    loop.port.submit(ThrowingWork(planted))
                    thrown.complete(name)
                }
                startLoop(loop, name).also { if (first) awaitStopped(loop) }
            })
        try {
            val failure = assertFailsWith<CoreLoopsClosed> { withContext(Dispatchers.IO) { connect(port, loops) } }
            assertSame(planted, failure.cause, "the connect names why its loop ended")
            // The recorded body keeps the evidence; reading it releases it, so keeping starts again after. The evidence
            // is the process's: a loop of another set (an earlier test's, stopping late) may have ended into it too.
            val name = thrown.await()
            val recorded = FlightEvidence.release().filterIsInstance<EndedLoop>().single { it.name == name }
            FlightEvidence.keep()
            assertSame(planted, assertIs<LoopStop.PassFailed>(recorded.end).failure, "the recording names the cause")

            val replaced = withContext(Dispatchers.IO) { connect(port, loops) }
            val payload = Random(7).nextBytes(PAYLOAD)
            assertContentEquals(
                payload,
                echoOver(replaced.connection.openStream(), payload),
                "a fresh loop serves the next connect",
            )
            replaced.connection.close(QuicError.NoError)
        } finally {
            loops.close()
        }
    }

    /**
     * Forced order: the connection already holds its share of a live loop when the loop's pass throws, before the
     * connection joins it. The connect fails as one placed on a loop that had stopped does, with the pass's cause.
     */
    @Test
    fun aConnectWhoseLoopsPassThrowsAfterItHoldsItsShareFailsWithThatCause() =
        recordedBlocking {
            skipOnMissingNativeLib(SharedClientLoopTests::class) {
                withEchoServer(realClock) { port ->
                    val planted = IllegalStateException("planted in a pass")
                    val held = java.util.concurrent.CountDownLatch(1)
                    val starts =
                        java.util.concurrent.atomic
                            .AtomicInteger()
                    val thrown = CompletableDeferred<String>()
                    // The loop's first pass waits on the connect, then throws: the connect has its share by then.
                    val loops =
                        LoopSet(1, clock = realClock, stack = testNetStack, starter = { loop, name ->
                            if (starts.getAndIncrement() == 0) {
                                loop.port.submit(HeldWork(held))
                                loop.port.submit(ThrowingWork(planted))
                                thrown.complete(name)
                            }
                            startLoop(loop, name)
                        })
                    try {
                        val failure =
                            assertFailsWith<CoreLoopsClosed> {
                                withContext(Dispatchers.IO) { connect(port, loops, wrapIo = { io -> io.also { held.countDown() } }) }
                            }
                        assertSame(planted, failure.cause, "the connect names why its loop ended")
                        val name = thrown.await()
                        FlightEvidence.release().filterIsInstance<EndedLoop>().single { it.name == name }
                        FlightEvidence.keep()
                    } finally {
                        loops.close()
                    }
                }
            }
        }

    @Test
    fun aConnectionThatEndsLeavesItsLoopAndIsNotPlacedAgainstIt() =
        recordedBlocking {
            skipOnMissingNativeLib(SharedClientLoopTests::class) {
                withEchoServer(realClock) { port ->
                    val loops = LoopSet(2, clock = realClock, stack = testNetStack, placing = LoopPlacing.Spread)
                    try {
                        val first = withContext(Dispatchers.IO) { connect(port, loops) }
                        first.connection.close(QuicError.NoError)
                        val deadline = System.nanoTime() + 10_000_000_000L
                        while (first.loop.connections.value() != 0L && System.nanoTime() < deadline) kotlinx.coroutines.delay(10)
                        assertEquals(0L, first.loop.connections.value(), "the ended connection left its loop")
                    } finally {
                        loops.close()
                    }
                }
            }
        }

    /**
     * The history line read after the echoes: a connection that already ended (on a slow host, one done early idles out
     * while the others still echo) or ends during the idle sample is counted as ended, and the others are still read.
     */
    @Test
    fun aConnectionThatEndsBeforeOrWhileItsHistoryIsReadIsCountedAndTheOthersAreRead() =
        recordedBlocking {
            skipOnMissingNativeLib(SharedClientLoopTests::class) {
                withEchoServer(realClock) { port ->
                    val loops = LoopSet(1, clock = realClock, stack = testNetStack)
                    try {
                        val clients = withContext(Dispatchers.IO) { List(3) { connect(port, loops) } }
                        val payload = Random(8).nextBytes(PAYLOAD)
                        clients.forEach { assertContentEquals(payload, echoOver(it.connection.openStream(), payload)) }
                        val (endedBefore, endedDuring, open) = clients
                        endedBefore.connection.close(QuicError.NoError)

                        val history = historyOf(clients) { endedDuring.connection.close(QuicError.NoError) }

                        assertTrue("1 of 3 connections had ended before their history was read" in history, history)
                        assertTrue("1 ended during the idle sample" in history, history)
                        open.connection.close(QuicError.NoError)
                    } finally {
                        loops.close()
                    }
                }
            }
        }

    /**
     * How far back each connection's recordings reach: under this load, the flight ring's records and the operation
     * trail's stages per echo and the seconds their held records span; then, the load over, how many records each writes
     * per second while idle, and so the seconds of silence each holds before it overwrites what came before.
     */
    private suspend fun historyOf(
        clients: List<CoreClient>,
        idle: suspend () -> Unit = { delay(IDLE_SAMPLE) },
    ): String {
        val ringSpans = ArrayList<Double>()
        val ringPerEcho = ArrayList<Double>()
        val opSpans = ArrayList<Double>()
        val opsPerEcho = ArrayList<Double>()
        val open = ArrayList<HeldBefore>()
        for (client in clients) {
            val events = ArrayList<TraceEvent>()
            when (client.connection.dumpFlight(TraceSink { events += it })) {
                FlightDump.ConnectionEnded -> continue
                FlightDump.Written -> Unit
            }
            val ring =
                when (val read = ringWritten(client)) {
                    is RingRead.Written -> read.records
                    is RingRead.Ended -> continue
                }
            val datagrams = events.filter { it !is TraceEvent.Op }
            if (datagrams.isNotEmpty()) ringSpans += (datagrams.last().at - datagrams.first().at).inWholeMilliseconds / MILLIS_PER_SECOND
            ringPerEcho += ring.toDouble() / ECHOES
            val trail = client.conn.ops.trail
            val stages = trail.records()
            if (stages.isNotEmpty()) opSpans += (stages.last().nanos - stages.first().nanos) / NANOS_PER_SECOND.toDouble()
            val ops = trail.written()
            opsPerEcho += ops.toDouble() / ECHOES
            open += HeldBefore(client, ring, ops)
        }
        idle()
        val ringIdle = ArrayList<Double>()
        val opsIdle = ArrayList<Double>()
        var endedIdle = 0
        for (before in open) {
            when (val read = ringWritten(before.client)) {
                is RingRead.Written -> {
                    ringIdle += (read.records - before.ring) / IDLE_SAMPLE.inWholeSeconds.toDouble()
                    val trail = before.client.conn.ops.trail
                    opsIdle += (trail.written() - before.ops) / IDLE_SAMPLE.inWholeSeconds.toDouble()
                }
                is RingRead.Ended -> endedIdle++
            }
        }

        fun spread(of: List<Double>) =
            if (of.isEmpty()) "none read" else "min %.2f, median %.2f, max %.2f".format(of.min(), of.sorted()[of.size / 2], of.max())
        return "[shared client loops] history per connection: ${clients.size - open.size} of ${clients.size} connections had " +
            "ended before their history was read, $endedIdle ended during the idle sample; flight ring $CLIENT_RING records, " +
            "${spread(ringPerEcho)} records/echo, its held records span ${spread(ringSpans)} s under load, " +
            "${spread(ringIdle)} records/s idle; operation trail $TEST_OPS stages, ${spread(opsPerEcho)} stages/echo, " +
            "its held stages span ${spread(opSpans)} s under load, ${spread(opsIdle)} stages/s idle"
    }

    /** A connection still open when its history was read, with the records its ring and trail had written by then. */
    private class HeldBefore(
        val client: CoreClient,
        val ring: Long,
        val ops: Long,
    )

    /** Every record a connection's flight ring was written, or that it had ended and nothing inside answers. */
    private sealed interface RingRead {
        class Written(
            val records: Long,
        ) : RingRead

        class Ended(
            val end: ConnEnd,
        ) : RingRead
    }

    /** Every record [client]'s flight ring was written, read inside its connection. */
    private suspend fun ringWritten(client: CoreClient): RingRead =
        when (val inside = client.connection.stallReport(STALL_BOUND).inside) {
            is InsideAnswer.Answered ->
                when (val flight = inside.view.flight) {
                    is FlightTail.Last -> RingRead.Written(flight.held + flight.overwritten)
                    is FlightTail.Empty -> RingRead.Written(0L)
                }
            is InsideAnswer.Ended -> RingRead.Ended(inside.end)
            is InsideAnswer.NoAnswer -> throw AssertionError("no answer from inside: $inside")
        }

    private suspend fun connect(
        port: Int,
        loops: LoopSet,
        wrapIo: (EndpointLinks) -> EndpointLinks = { it },
    ): CoreClient =
        coreConnect(
            mismatch = MismatchResponse.Fail,
            host = Host("127.0.0.1"),
            port = port,
            identity = Host("localhost"),
            options = coreTestOptions,
            factory = BufferFactory.Default,
            api = loadQuicheApi(),
            deadline = ConnectDeadline.after(20.seconds, realClock.clocks),
            readPolicy = Deadline.Within(20.seconds),
            writePolicy = Deadline.Within(20.seconds),
            wrapIo = wrapIo,
            loops = loops,
            flight = FlightSize(CLIENT_RING, ops = TEST_OPS),
        )

    /** The path marks of [client]'s flight recording, in order. */
    private suspend fun marksOf(client: CoreClient): List<String> {
        val recorded = ArrayList<TraceEvent>()
        client.connection.dumpFlight(TraceSink { recorded += it })
        return recorded.filterIsInstance<TraceEvent.PathState>().map { it.phase }
    }

    /**
     * The server's connections that are still open when the test's clients are gone: a client whose socket or loop failed
     * never sent a close, so its server-side connection only ends at its idle timeout (RFC 9000 10.1), which the server's
     * teardown would wait for: a close with [QuicError.NoError] is the connection's graceful one, which waits for the
     * peer to acknowledge what it was sent (5 s in the fixture's close of it, then the rest of the 10 s idle timeout in
     * `server.close()`). This test is not about that wait, so the server ends them now, immediately.
     */
    private fun endWhatTheVanishedClientLeft(served: List<CoreConnection>) {
        served
            .filter { it.end() is EdgeEnd.Open }
            .forEach { it.submit(ChosenCloseWork(CloseChoice.Immediate(QuicError.NoError)), CallerPlace.HandToLoop) }
    }

    /** The real socket's io, until a failure is planted: then each receive throws it, until another socket carries. */
    private class FailingIo(
        private val real: EndpointLinks,
    ) : EndpointLinks by real {
        @Volatile
        var plant: Throwable = NOT_PLANTED

        @Volatile
        private var carrying = SocketTicket.FIRST

        override fun receive(
            ticket: SocketTicket,
            into: ReceiveBatch,
        ): ReceiveResult {
            val now = plant
            if (now !== NOT_PLANTED && ticket == carrying) throw now
            return real.receive(ticket, into)
        }

        override fun carry(
            ticket: SocketTicket,
            left: LeftWrites,
        ) {
            real.carry(ticket, left)
            carrying = ticket
            plant = NOT_PLANTED
        }
    }

    private companion object {
        const val CONNECTIONS = 64
        const val ECHOES = 1_000
        const val NANOS_PER_MILLI = 1_000_000L
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val PAYLOAD = 100
        const val MILLIS_PER_SECOND = 1_000.0
        val STALL_BOUND = 2.seconds

        val IDLE_SAMPLE = 3.seconds

        /** Production's client flight ring, which these connections use. */
        val CLIENT_RING = CLIENT_FLIGHT.records

        /**
         * The operation trail of these connections: production's holds about 25 echoes, a fraction of a second here; this
         * holds 10 s of echoes at the API 29-35 emulators' rate (8 to 15 echoes a second a connection, 9 stages each).
         */
        const val TEST_OPS = 4096

        /**
         * The resume trail of this body: on an API 29 emulator its coroutines resumed and suspended 461,689 times in
         * 98.9 s, 4,700 a second, so the default 4096 held under a second; this holds 14 s, more than the 5 s a silent
         * connection takes to be named.
         */
        const val TRAIL_EVENTS = 65_536
        const val STALL_WINDOW_SECONDS = 20L

        /**
         * Where the writers and readers run: a view of `Dispatchers.IO` as wide as `Dispatchers.Default`. On
         * kotlinx.coroutines 1.11.0 a `Dispatchers.Default` task can strand: a CPU worker queues a resume in its own
         * queue, takes a blocking task before it, gives up its CPU permit, then parks without running the resume, which
         * waits until a worker holding a permit runs out of all other work, under 63 busy echoes for longer than the idle
         * timeout (kotlinx.coroutines #4751, unreleased). A blocking task in a worker's queue is run by that worker.
         */
        val ECHO_DISPATCHER = Dispatchers.IO.limitedParallelism(maxOf(2, Runtime.getRuntime().availableProcessors()), "echoes")

        /** Half the connections' 10 s idle timeout: a connection silent this long is named while it is still open. */
        const val SILENT_NANOS = 5_000_000_000L
        val NOT_PLANTED = IllegalStateException()
    }

    private class PlantedError : Error()

    /** Loop work that throws [planted] when the loop runs it. */
    private class ThrowingWork(
        private val planted: Exception,
    ) : LoopWork() {
        override fun run(port: LoopPort<LoopWork, ConnEnd>) = throw planted

        override fun gone(end: ConnEnd) = Unit
    }

    /** Loop work that holds its pass until [released] opens, bounded: what is queued after it runs only then. */
    private class HeldWork(
        private val released: java.util.concurrent.CountDownLatch,
    ) : LoopWork() {
        override fun run(port: LoopPort<LoopWork, ConnEnd>) {
            holdingALoopOnPurpose("the fixture holds the loop's pass so the connect holds its share before the pass throws") {
                if (!released.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw AssertionError("the connect never held its share")
            }
        }

        override fun gone(end: ConnEnd) = Unit
    }

    /** Waits, bounded, until [loop] has stopped. */
    private fun awaitStopped(loop: Loop) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (loop.life.load() !is LoopLife.Stopped) {
            if (System.nanoTime() > deadline) throw AssertionError("the loop did not stop")
            Thread.sleep(1)
        }
    }
}

/** Whether a connection went silent while the others advanced, and which. */
private sealed interface Silence {
    data object None : Silence

    class Of(
        val index: Int,
    ) : Silence
}

/**
 * Where each connection's echo stands, stamped as it goes: the times its write began and returned, its reader started
 * and its last read returned, and its last completed echo. A connection whose echoes stop while others advance is named
 * with them and with what the connection says inside.
 */
private class EchoMarks(
    connections: Int,
    private val began: Long,
) {
    private val advanced = AtomicLongArray(connections).also { for (i in 0 until connections) it.set(i, began) }
    private val writeBegun = AtomicLongArray(connections)
    private val writeReturned = AtomicLongArray(connections)
    private val readerStarted = AtomicLongArray(connections)
    private val readReturned = AtomicLongArray(connections)

    fun advanced(index: Int) = advanced.set(index, System.nanoTime())

    /** The first connection not done that has not advanced for [bound] nanos while another advanced since. */
    fun silent(
        bound: Long,
        echoes: Int,
        echoed: AtomicIntegerArray,
    ): Silence {
        val now = System.nanoTime()
        val newest = (0 until echoed.length()).maxOf { advanced.get(it) }
        for (i in 0 until echoed.length()) {
            if (echoed.get(i) < echoes && now - advanced.get(i) > bound && newest - advanced.get(i) > bound) return Silence.Of(i)
        }
        return Silence.None
    }

    /** [echoOver], stamped. */
    suspend fun echo(
        index: Int,
        stream: QuicByteStream,
        payload: ByteArray,
    ): ByteArray {
        val received = ReceivedBytes(payload.size)
        coroutineScope {
            val reader =
                async(CoroutineName("reader-$index")) {
                    readerStarted.set(index, System.nanoTime())
                    while (received.size < payload.size) {
                        val read = stream.read(10.seconds) { received.add(it) }
                        readReturned.set(index, System.nanoTime())
                        if (read !is ScopedReadResult.Data<*>) break
                    }
                }
            writeBegun.set(index, System.nanoTime())
            val out =
                BufferPool.io.allocate(payload.size.bytes).apply {
                    writeBytes(payload)
                    resetForRead()
                }
            try {
                stream.writeFully(out, 10.seconds)
            } finally {
                out.freeNativeMemory()
            }
            writeReturned.set(index, System.nanoTime())
            reader.await()
        }
        return received.toByteArray()
    }

    /** The silent connection [index], its marks read before its stall report is asked for, since asking runs work inside it. */
    suspend fun named(
        index: Int,
        client: CoreClient,
        done: Int,
    ): AssertionError {
        val now = System.nanoTime()

        fun ago(marks: AtomicLongArray) = marks.get(index).let { if (it == 0L) "never" else "${(now - it) / NANOS_PER_MILLI} ms ago" }
        val marks =
            "connection $index silent after $done echoes: last echo ${ago(advanced)}; write began ${ago(writeBegun)}, " +
                "returned ${ago(writeReturned)}; reader started ${ago(readerStarted)}, last read returned ${ago(readReturned)}; " +
                "counts before ${countsOf(client.conn.counts.seen())}"
        // The trail is read from here, without entering the connection: every operation not finished, with the stages it reached.
        val ops = client.conn.ops
        val pending = pendingTrails(ops.trail.records(), ops.now())
        val report = client.connection.stallReport(STALL_REPORT_BOUND)
        return AssertionError(
            "$marks; pending operations: ${pending.ifEmpty { listOf("none") }.joinToString(" | ")}; " +
                "stall report ${report.life::class.simpleName}, ${insideOf(report.inside)}, counts after ${countsOf(report.counts)}",
        )
    }

    private fun countsOf(seen: CountsSeen) =
        "[in place ${seen.enteredInPlace}, left for holder ${seen.leftForHolder}, handed to loop ${seen.handedToLoop}, " +
            "copied ${seen.datagramsCopied}, dropped ${seen.datagramsDropped}]"

    private fun insideOf(inside: InsideAnswer): String =
        when (inside) {
            is InsideAnswer.Answered ->
                "answered: quiche ${waitOf(inside.view.quiche)}, deadline ${deadlineOf(inside.view.deadline)}, " +
                    "${inside.view.liveStreams} live streams, flight ${tailOf(inside.view.flight)}"
            is InsideAnswer.NoAnswer -> "no answer from inside within ${inside.waited}"
            is InsideAnswer.Ended -> "ended ${inside.end::class.simpleName}"
        }

    private fun waitOf(wait: QuicheWait) =
        when (wait) {
            is QuicheWait.Unarmed -> "unarmed"
            is QuicheWait.Due -> "due in ${wait.after}"
        }

    private fun deadlineOf(deadline: ArmedDeadline) =
        when (deadline) {
            is ArmedDeadline.Unarmed -> "unarmed"
            is ArmedDeadline.Due -> "due in ${deadline.after}"
        }

    private fun tailOf(tail: FlightTail) =
        when (tail) {
            is FlightTail.Empty -> "empty"
            is FlightTail.Last -> "last ${tail.kind} ${tail.ago} ago of ${tail.held} held"
        }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
        val STALL_REPORT_BOUND = 2.seconds
    }
}
