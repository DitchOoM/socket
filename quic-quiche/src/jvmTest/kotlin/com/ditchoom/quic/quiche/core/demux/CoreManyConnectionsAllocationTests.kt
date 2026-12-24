package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.core.edge.LOOP_THREAD
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.allocationSamples
import com.ditchoom.quic.quiche.core.testing.loopGateOfThisStack
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.testing.withDescriptorsAbove127
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.junit.Rule
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * What the loops allocate per 64-byte echo when [CONNECTIONS] client connections echo at once against a core server in
 * the same process: the client loops and the server's loop, counted together with the JVM's per-thread allocation
 * counter after warm-up. Many connections share each loop, so a loop serves several in one pass, callers find lanes and
 * copy slots taken, and connections' timers fire together: work one connection alone never reaches. The echo handlers
 * and callers run on the application's threads and are not counted.
 *
 * The gate is the stack's: the native stack allocates nothing per datagram on its own account. The JDK stack, left on
 * Windows only, adds what NIO allocates inside its own calls: `WEPollSelectorImpl` boxes each ready descriptor (a
 * Windows socket handle is never in the `Integer` cache), and `DatagramChannel.receive` builds a new
 * [java.net.InetSocketAddress] for every datagram whose sender is not the previous datagram's, which with 64 peers taking
 * turns is nearly every one.
 */
class CoreManyConnectionsAllocationTests {
    @get:Rule
    val noLeak: org.junit.rules.TestRule = NoServerLoopLeft()

    private val loops = LoopSet(2, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun echoesOnManyConnectionsAllocateLittleOnTheLoops() =
        recordedBlocking {
            withDescriptorsAbove127 {
                withCoreEchoServer(realClock, factory = BufferPool.io) { server ->
                    // Started before the first connect, so the recorder's one-time start-up (class initialisation, its repository), which
                    // takes seconds on a busy machine, never falls between the warm-up and the measured echoes, where every connection
                    // sits idle against its 10 s idle timeout. The samples counted are the ones taken after the warm-up.
                    val recording = jdk.jfr.Recording()
                    recording.enable("jdk.ObjectAllocationSample").with("throttle", "1000000/s").withStackTrace()
                    recording.start()
                    // The early clients sit idle while the later ones set up their sockets, which takes as long as the machine takes
                    // (10.8 ms a socket on a WSL2 host): neither the idle timeout nor the connect deadline counts it.
                    val still = HandClock().clocks()
                    val patient = coreTestOptions.withIdleTimeout((IdleTimeout.After.of(SETUP_IDLE) as IdleTimeout.After.Made.Ok).timeout)
                    val clients =
                        List(CONNECTIONS) {
                            connectCore(realClock, server.port, loops = loops, factory = BufferPool.io, options = patient, clocks = still)
                        }
                    val streams = clients.map { it.connection.openStream() }
                    val payloads = List(CONNECTIONS) { payload() }
                    echoes(streams, payloads, WARM_UP)
                    val loopIds = loopThreads().map { it.id }
                    val measuredFrom = java.time.Instant.now()
                    // The loops' summed bytes of the round that held the least of them: a one-off charge is in one round, not all.
                    val rounds = AllocationWindows.roundsOn(loopIds.toLongArray(), ROUNDS) { echoes(streams, payloads, MEASURED / ROUNDS) }
                    val perEcho =
                        (0 until ROUNDS).minOf { r -> loopIds.indices.sumOf { rounds.all(it)[r] } }.toDouble() /
                            (CONNECTIONS * (MEASURED / ROUNDS))
                    // The connections end before the recording is read: reading it takes as long as the machine makes it.
                    clients.forEach { it.connection.close(QuicError.NoError) }
                    recording.stop()
                    val where = breakdown(recording, measuredFrom)
                    println(
                        "[core many-connection allocation] loops %.1f B/echo over %d connections\n%s".format(perEcho, CONNECTIONS, where),
                    )
                    val gate = loopGateOfThisStack(LOOP_GATE, JDK_LOOP_GATE)
                    assertTrue(
                        perEcho <= gate,
                        "the loops allocated %.1f B/echo over %d connections (gate %d):\n%s".format(perEcho, CONNECTIONS, gate, where),
                    )
                }
            }
        }

    /** Every connection echoes [count] times, all at once. */
    private suspend fun echoes(
        streams: List<QuicByteStream>,
        payloads: List<PlatformBuffer>,
        count: Int,
    ) = coroutineScope {
        streams.indices
            .map { i -> async(Dispatchers.Default) { repeat(count) { roundTrip(streams[i], payloads[i]) } } }
            .awaitAll()
    }

    private fun payload(): PlatformBuffer =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    private fun loopThreads(): List<Thread> =
        Thread.getAllStackTraces().keys.filter { it.name.startsWith(LOOP_THREAD) || it.name == SERVER_LOOP_THREAD }

    /** The top allocation sites on the loop threads, in bytes per echo. */
    private fun breakdown(
        recording: jdk.jfr.Recording,
        from: java.time.Instant,
    ): String {
        val dump =
            java.nio.file.Files
                .createTempFile("core-many", ".jfr")
        recording.dump(dump)
        val sites = HashMap<String, Long>()
        allocationSamples(dump) { it.startsWith(LOOP_THREAD) || it == SERVER_LOOP_THREAD }
            .filter { it.startTime >= from }
            .forEach { e ->
                val frames =
                    e.stackTrace?.frames.orEmpty().take(8).joinToString(" < ") {
                        "${it.method.type.name.substringAfterLast('.')}.${it.method.name}:${it.lineNumber}"
                    }
                sites.merge("${e.getClass("objectClass").name} @ $frames", e.getLong("weight"), Long::plus)
            }
        java.nio.file.Files
            .delete(dump)
        return sites.entries
            .sortedByDescending { it.value }
            .take(15)
            .joinToString("\n") { "  %.2f B/echo %s".format(it.value.toDouble() / (CONNECTIONS * MEASURED), it.key) }
    }

    private suspend fun roundTrip(
        stream: QuicByteStream,
        payload: PlatformBuffer,
    ) {
        payload.position(0)
        stream.writeAvailable(payload, 10.seconds)
        var received = 0
        while (received < payload.limit()) {
            val result = stream.read(10.seconds)
            val resultBytes = result.bufferOrNull() ?: fail("the echo ended early: $result")
            received += resultBytes.remaining()
            resultBytes.freeIfNeeded()
        }
    }

    private companion object {
        const val CONNECTIONS = 64
        val SETUP_IDLE = 10.minutes
        const val PAYLOAD = 64
        const val WARM_UP = 500
        const val MEASURED = 1_000
        const val ROUNDS = 4
        const val LOOP_GATE = 16

        /** Measured on Windows at 297 B/echo (run 44471687771), 514 before the receive kept its keys per sender. */
        const val JDK_LOOP_GATE = 400
    }
}
