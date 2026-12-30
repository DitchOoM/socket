package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamException
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.demux.SERVER_LOOP_THREAD
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.sched.HandlerHome
import com.ditchoom.quic.quiche.core.sched.HandlerPool
import com.ditchoom.quic.quiche.core.sched.HandlerThreads
import com.ditchoom.quic.quiche.core.sched.LoopHandlers
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.allocationSamples
import com.ditchoom.quic.quiche.core.testing.loopGateOfThisStack
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.session.QuicSessionId
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * What a server allocates per stream a handler handles: on its pool threads, which make the handler's coroutine and
 * its stream, and on its loop, which only resumes the acceptor with the stream and the handler with its read.
 *
 * Measured on JDK 25, coroutine debug mode off (the task turns it off), through the public `acceptEachStream`: a handler that
 * returns at once costs the pool 1,616 B and one that reads once first 2,120 B. Of that, the handler's coroutine is its block (made twice,
 * as a suspend lambda is), its context, its job and its node in the acceptor's job, about 330 B; the rest is the
 * stream's halves and wrappers, the read and the close's FIN, and the test's own handler frames. The acceptor waits for
 * each stream in one frame it keeps. The hand-off allocates nothing: a step is a ring slot, a ready lane a ring push.
 * The loop's share is the incoming-stream record and its queue's segments, about 35 B per stream, and nothing per echo
 * to a pool handler. Per connection offered, the loop makes the connection's seat and lane and the offer's step, about
 * 690 B. Every gate reads the threads' exact allocation counters, which vary by under 1 %; each sits a little over its
 * measurement.
 */
class HandlerAllocationTests {
    /** These gates measure the workers' pool: the server's handlers run there, as a stream placed off its loop does. */
    private val workers = ServerConfig(handlers = HandlerChoice.Workers, clocks = realClock.clocks)

    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aHandlerThatClosesItsStreamCostsLittlePerStream() = measure("closes", POOL_GATE_CLOSES) { }

    @Test
    fun aHandlerThatReadsOnceThenClosesCostsLittleMorePerStream() =
        measure("reads once", POOL_GATE_READS) { stream -> stream.receive.seam.read { it.remaining() } }

    /** The same streams read by a collector of the connection's streams off the pool: what the loop pays without it. */
    @Test
    fun theLoopsShareOfAStreamIsTheSameWithoutThePool() =
        measure("closes, no pool", Int.MAX_VALUE, loopGate = Int.MAX_VALUE, onConnection = { connection, handled ->
            connection.eachStream { stream ->
                launch(Dispatchers.Default) {
                    stream.close()
                    handled.incrementAndGet()
                }
            }
        })

    /**
     * What the loop allocates in the pool's code for each connection it offers: the connection's seat, made as the
     * connection is accepted, then in the pass that offers it the lane the offer makes and the offer's step. The calls
     * are the loop's own, on this thread as the loop, with the pool's threads running the offers; the thread's exact
     * allocation counter reads them, so nothing of the handshake around them counts.
     */
    @Test
    fun theLoopAllocatesLittleInThePoolPerOfferedConnection() {
        val windows = AllocationWindows.Tally()
        repeat(OFFER_ROUNDS) { offerRound(windows) }
        val best = windows.smallest.toDouble() / CONNECTIONS
        println("[handler allocation] offer: loop B/connection in the pool's code, smallest of $OFFER_ROUNDS rounds: %.2f".format(best))
        // A real per-offer allocation happens in every round; a compile request's string resolution, once.
        assertTrue(
            best <= OFFER_GATE,
            "the loop allocated %.2f B in the pool's code per offered connection at best of $OFFER_ROUNDS rounds (gate %d)"
                .format(best, OFFER_GATE),
        )
    }

    /** One window: the loop offers [CONNECTIONS] seats on its own thread, after [WARM_CONNECTIONS] warm ones; B per connection. */
    private fun offerRound(windows: AllocationWindows.Tally) {
        val pool = HandlerPool(HandlerThreads.Own(HandlerPool.SERVER_THREADS), "offer-allocation", ::poolContained, clock = realClock)
        val loop = LoopHandlers(Runnable { }, "offer-loop", HandlerPool.DEFAULT_STALL_BOUND, clock = realClock)
        val outbox = loop.outbox
        val seats = HandlerSeats(HandlerHome.Workers(pool), loop)
        val ran = AtomicLong()
        val offered = Runnable { ran.incrementAndGet() }
        val ids = Array(WARM_CONNECTIONS + CONNECTIONS) { QuicSessionId("offered-$it") }
        val kept = ArrayList<HandlerSeat>(ids.size)

        fun offerOne(id: QuicSessionId) {
            val seat = seats.seat(id)
            outbox.begin()
            seat.offer(offered)
            outbox.end()
            kept += seat
        }
        try {
            for (i in 0 until WARM_CONNECTIONS) offerOne(ids[i])
            windows.window { for (i in WARM_CONNECTIONS until ids.size) offerOne(ids[i]) }
            val until = System.nanoTime() + HANDLER_RETURNS_WITHIN.inWholeNanoseconds
            while (ran.get() < ids.size && System.nanoTime() < until) Thread.sleep(1)
            assertTrue(ran.get() == ids.size.toLong(), "the pool ran ${ran.get()} of ${ids.size} offers")
        } finally {
            pool.stop()
        }
    }

    @Test
    fun theLoopAllocatesNothingToResumeAHandlerPerEcho() =
        recordedBlocking {
            skipOnMissingNativeLib(HandlerAllocationTests::class) {
                withCoreServer(realClock, config = workers, onConnection = { connection ->
                    connection.acceptEachStream { stream ->
                        while (stream.read(10.seconds) { stream.writeFully(it, 10.seconds) } is ScopedReadResult.Data<*>) Unit
                        stream.close()
                    }
                }) { server ->
                    val client = connectCore(realClock, server.port, loops = loops, factory = BufferPool.io)
                    val stream = client.connection.openStream()
                    val payload =
                        BufferPool.io.allocate(ECHO_BYTES.bytes).apply {
                            repeat(ECHO_BYTES) { writeByte(it.toByte()) }
                            resetForRead()
                        }

                    suspend fun echo() {
                        payload.position(0)
                        stream.writeAvailable(payload, 10.seconds)
                        var received = 0
                        while (received < ECHO_BYTES) {
                            val read = stream.read(10.seconds)
                            val readBytes = read.bufferOrNull() ?: fail("the echo ended early: $read")
                            received += readBytes.remaining()
                            readBytes.freeIfNeeded()
                        }
                    }
                    repeat(WARM_UP) { echo() }
                    val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
                    val loop =
                        Thread
                            .getAllStackTraces()
                            .keys
                            .first { it.name == SERVER_LOOP_THREAD }
                            .id
                    val perEcho =
                        AllocationWindows
                            .roundsOn(longArrayOf(loop), LOOP_ROUNDS) { repeat(ECHOES / LOOP_ROUNDS) { echo() } }
                            .smallest(0)
                            .toDouble() / (ECHOES / LOOP_ROUNDS)
                    println("[handler allocation] echo: server loop %.2f B/echo".format(perEcho))
                    client.connection.close(QuicError.NoError)
                    assertTrue(perEcho < LOOP_GATE, "the server loop allocated %.2f B per echo to a pool handler".format(perEcho))
                }
            }
        }

    private fun measure(
        what: String,
        poolGate: Int,
        handler: suspend (QuicStream) -> Unit,
    ) = measure(what, poolGate, onConnection = { connection, handled ->
        connection.public().acceptEachStream {
            handler(this as QuicStream)
            handled.incrementAndGet()
        }
    })

    private fun measure(
        what: String,
        poolGate: Int,
        loopGate: Int = LOOP_STREAM_GATE,
        onConnection: suspend CoroutineScope.(CoreConnection, AtomicLong) -> Unit,
    ) = recordedBlocking {
        skipOnMissingNativeLib(HandlerAllocationTests::class) {
            val handled = AtomicLong()
            withCoreServer(realClock, config = workers, onConnection = { connection -> onConnection(connection, handled) }) { server ->
                val client = connectCore(realClock, server.port, loops = loops, factory = BufferPool.io)
                val payload = BufferPool.io.allocate(1.bytes).apply { writeByte(1) }

                suspend fun oneStream() {
                    val target = handled.get() + 1
                    val stream = client.connection.openStream()
                    payload.position(0)
                    try {
                        stream.writeAvailable(payload, 10.seconds)
                        stream.close()
                    } catch (_: QuicStreamException) {
                        // A handler that returned with bytes unread stopped the stream first: it was handled all the same.
                    }
                    when (val awaited = awaitCount(handled, target, HANDLER_RETURNS_WITHIN)) {
                        is CountAwaited.Reached -> Unit
                        is CountAwaited.NotReached ->
                            fail("the handler of stream ${stream.streamId} did not return within ${awaited.waited}")
                    }
                }
                repeat(WARM_UP) { oneStream() }
                val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
                val all = Thread.getAllStackTraces().keys
                val pool = all.filter { it.name.startsWith(SERVER_HANDLER_THREAD) }.map { it.id }
                val loop = all.first { it.name == SERVER_LOOP_THREAD }.id

                val recording = jdk.jfr.Recording()
                recording.enable("jdk.ObjectAllocationSample").with("throttle", "off").withStackTrace()
                recording.start()
                // A cost of every stream is in every round; a class the JVM loads once on the loop (about 40 kB) is in one. The pool's
                // threads are held to their smallest round too: the loop is thread 0, the pool's threads follow.
                val measured =
                    AllocationWindows.roundsOn((listOf(loop) + pool).toLongArray(), LOOP_ROUNDS) {
                        repeat(MEASURED / LOOP_ROUNDS) { oneStream() }
                    }
                val perRound = (MEASURED / LOOP_ROUNDS).toDouble()
                val loopRounds = measured.all(0).map { it / perRound }
                val perStream = (0 until LOOP_ROUNDS).minOf { r -> pool.indices.sumOf { measured.all(it + 1)[r] } } / perRound
                val loopPerStream = measured.smallest(0) / perRound
                recording.stop()
                println("[handler allocation] $what: pool %.0f B/stream, loop %.0f B/stream".format(perStream, loopPerStream))
                println("loop rounds: " + loopRounds.joinToString { "%.0f".format(it) })
                println("pool:\n" + sites(recording) { it.startsWith(SERVER_HANDLER_THREAD) })
                println("loop:\n" + sites(recording) { it == SERVER_LOOP_THREAD })
                client.connection.close(QuicError.NoError)
                assertTrue(
                    perStream <= poolGate,
                    "$what: the pool allocated %.0f B per handled stream (gate %d)".format(perStream, poolGate),
                )
                assertTrue(loopPerStream <= loopGate, "$what: the loop allocated %.0f B per handled stream".format(loopPerStream))
            }
        }
    }

    /** The pool threads' top allocation sites, in bytes per stream. */
    private fun sites(
        recording: jdk.jfr.Recording,
        onThread: (String) -> Boolean,
    ): String {
        val dump =
            java.nio.file.Files
                .createTempFile("handler-allocation", ".jfr")
        recording.dump(dump)
        val sites = HashMap<String, Long>()
        allocationSamples(dump, onThread).forEach { e ->
            val frames =
                e.stackTrace
                    ?.frames
                    .orEmpty()
                    .dropWhile { frame ->
                        LINKAGE_PACKAGES.any {
                            frame.method.type.name
                                .startsWith(it)
                        }
                    }.take(5)
                    .joinToString(" < ") { "${it.method.type.name.substringAfterLast('.')}.${it.method.name}" }
            sites.merge("${e.getClass("objectClass").name} @ $frames", e.getLong("weight"), Long::plus)
        }
        java.nio.file.Files
            .delete(dump)
        return sites.entries
            .sortedByDescending { it.value }
            .take(25)
            .joinToString("\n") { "  ${it.value / MEASURED} B/stream ${it.key}" }
    }

    private companion object {
        const val WARM_CONNECTIONS = 2_000

        /** The JDK's class-linking frames: a site skips them, so a lambda first linked while measured names its caller. */
        val LINKAGE_PACKAGES = listOf("jdk.internal.", "java.lang.invoke.", "sun.invoke.", "java.lang.Class")
        const val WARM_UP = 2_000
        const val MEASURED = 5_000
        const val LOOP_ROUNDS = 5
        const val POOL_GATE_CLOSES = 1_650
        const val POOL_GATE_READS = 2_160
        const val CONNECTIONS = 10_000
        const val OFFER_GATE = 720
        const val OFFER_ROUNDS = 8
        const val ECHO_BYTES = 64
        const val ECHOES = 20_000

        /** Past the handler's own 10 s read and write deadlines: a handler stuck on either has failed by then. */
        val HANDLER_RETURNS_WITHIN = 15.seconds

        /**
         * The loop's gates, per stream and per echo. On the JDK stack (Windows) its selector boxes each ready socket
         * handle, 16 B a wake inside NIO: 59 B per stream and 18.7 B per echo measured there (run 44970928619).
         */
        val LOOP_STREAM_GATE = loopGateOfThisStack(40, 96)
        val LOOP_GATE = loopGateOfThisStack(1.0, 40.0)
    }
}
