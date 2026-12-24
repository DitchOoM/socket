package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.allocationSamples
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.testing.withDescriptorsAbove127
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import org.junit.Rule
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * What the server's loop thread allocates per 64-byte echo from one connection, measured with the JVM's per-thread
 * allocation counter after warm-up. The echo handler runs on the application's threads and enters the connection in
 * place, so what is counted is the loop's own work for one datagram in and one datagram out. That work allocates nothing:
 * one peer keeps sending, so the JDK hands back the same sender object and the seam reuses its path key, the connection
 * is found in the route table by its id without a key object, and quiche reads the datagram where the socket wrote it.
 * About 104 bytes per echo remain, and both are what a suspended read forces on whoever resumes it: the task kotlinx
 * makes to dispatch the resumed read to the application's dispatcher, and the completed-continuation state it keeps so a
 * cancelled read can free its buffer. Buffers come from the pooled `BufferPool.io`, so the count does not depend on how the JDK frees a native segment. The gate is twice the measurement, for JIT inlining that differs by JDK and host.
 */
class CoreServerAllocationTests {
    @get:org.junit.Rule
    val noLeak: org.junit.rules.TestRule = NoServerLoopLeft()

    /** Client loops of this class's own, so connections it leaves ending never share a thread with another test's. */
    private val loops = LoopSet(2, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun theServerLoopAllocatesLittlePerEcho() =
        recordedBlocking {
            withDescriptorsAbove127 {
                withCoreEchoServer(realClock, factory = BufferPool.io) { server ->
                    val client = connectCore(realClock, server.port, loops = loops, factory = BufferPool.io)
                    val stream = client.connection.openStream()
                    val payload =
                        BufferPool.io.allocate(PAYLOAD.bytes).apply {
                            repeat(PAYLOAD) { writeByte(it.toByte()) }
                            resetForRead()
                        }
                    repeat(WARM_UP) { roundTrip(stream, payload) }
                    val loop =
                        Thread
                            .getAllStackTraces()
                            .keys
                            .first { it.name == SERVER_LOOP_THREAD }
                            .id
                    val recording = jdk.jfr.Recording()
                    recording.enable("jdk.ObjectAllocationSample").with("throttle", "1000000/s").withStackTrace()
                    recording.start()
                    val rounds =
                        AllocationWindows.roundsOn(longArrayOf(loop), ROUNDS) { repeat(MEASURED / ROUNDS) { roundTrip(stream, payload) } }
                    val perEcho = rounds.smallest(0).toDouble() / (MEASURED / ROUNDS)
                    recording.stop()
                    println("[core server allocation] loop %.1f B/echo\n%s".format(perEcho, breakdown(recording)))
                    client.connection.close(QuicError.NoError)
                    assertTrue(perEcho <= LOOP_GATE, "the server loop allocated %.1f B/echo (gate %d)".format(perEcho, LOOP_GATE))
                }
            }
        }

    /** The top allocation sites on the server's loop thread, in bytes per echo. */
    private fun breakdown(recording: jdk.jfr.Recording): String {
        val dump =
            java.nio.file.Files
                .createTempFile("core-server", ".jfr")
        recording.dump(dump)
        val sites = HashMap<String, Long>()
        allocationSamples(dump) { it == SERVER_LOOP_THREAD }
            .forEach { e ->
                val frames =
                    e.stackTrace?.frames.orEmpty().take(6).joinToString(" < ") {
                        "${it.method.type.name.substringAfterLast('.')}.${it.method.name}"
                    }
                sites.merge("${e.getClass("objectClass").name} @ $frames", e.getLong("weight"), Long::plus)
            }
        java.nio.file.Files
            .delete(dump)
        return sites.entries
            .sortedByDescending { it.value }
            .take(12)
            .joinToString("\n") { "  ${it.value / MEASURED} B/echo ${it.key}" }
    }

    private suspend fun roundTrip(
        stream: com.ditchoom.quic.quiche.QuicByteStream,
        payload: com.ditchoom.buffer.PlatformBuffer,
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
        const val PAYLOAD = 64
        const val WARM_UP = 5_000
        const val MEASURED = 20_000
        const val ROUNDS = 4
        const val LOOP_GATE = 210
    }
}
