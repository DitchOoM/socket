@file:OptIn(ExperimentalSansIoApi::class, NativeRuntimeApi::class, ExperimentalNativeApi::class, ExperimentalStdlibApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.outcome.getOrElse
import com.ditchoom.io.write
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readString
import kotlinx.coroutines.runBlocking
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.Platform
import kotlin.native.runtime.GC
import kotlin.native.runtime.GCInfo
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * What one TLS handshake with this library's own server allocates and takes, over loopback with this library's own client
 * (the 2x2 pair of the JVM's ServerTlsPerfTest, "ours / ours"). Reported, not pinned: the figure is the whole process
 * (client, server, the Network.framework callbacks), counted by the collector's account of two collections with none
 * between them, which is exact in objects. Run by `:tcp:nativeAllocationGate` on the optimized binary; a debug binary
 * allocates several times as much for the same code, so it reports timings only.
 */
class AppleServerHandshakeGates {
    @Test
    fun aServerHandshakeIsCounted() =
        runBlocking {
            withTlsServer(AppleServerHandshakeGates::class) { port ->
                suspend fun handshake() {
                    connectTcp(
                        Dial("127.0.0.1", port),
                        TransportConfig.Default,
                        tls = TlsConfig.Insecure,
                        options = TcpOptions.Default.withNoDelay(),
                    ) {
                        write { writeText("x") }.getOrElse { error("not written: $it") }
                        assertTrue(readString(deadline = 10.seconds) == "x")
                    }.orReturn { error("no connection: $it") }
                }
                repeat(20) { handshake() }
                // wall: 200 sequential handshakes, each connect to first echo, p50 and p99
                val micros = LongArray(HANDSHAKES)
                for (i in 0 until HANDSHAKES) {
                    val began = TimeSource.Monotonic.markNow()
                    handshake()
                    micros[i] = began.elapsedNow().inWholeMicroseconds
                }
                micros.sort()
                println(
                    "[handshake] ours/ours $HANDSHAKES sequential connect+echo+close: p50=${micros[HANDSHAKES / 2]} us " +
                        "p99=${micros[HANDSHAKES * 99 / 100]} us, ${1_000_000L * HANDSHAKES / micros.sum()} handshakes/s",
                )
                // wall: 2000 echoes of 1 byte on one connection, the JVM perf test's round-trip figure
                val trips = LongArray(TRIPS)
                connectTcp(
                    Dial("127.0.0.1", port),
                    TransportConfig.Default,
                    tls = TlsConfig.Insecure,
                    options = TcpOptions.Default.withNoDelay(),
                ) {
                    for (i in 0 until TRIPS) {
                        val began = TimeSource.Monotonic.markNow()
                        write { writeText("x") }.getOrElse { error("not written: $it") }
                        assertTrue(readString(deadline = 10.seconds) == "x")
                        trips[i] = began.elapsedNow().inWholeMicroseconds
                    }
                }.orReturn { error("no connection: $it") }
                trips.sort()
                println(
                    "[handshake] ours/ours echo round trip on one connection: p50=${trips[TRIPS / 2]} us p99=${trips[TRIPS * 99 / 100]} us",
                )
                if (Platform.isDebugBinary) {
                    println(
                        "SKIPPED-VACUOUS: handshake objects: a debug binary is not the code that ships (nativeAllocationGate runs the release one)",
                    )
                    return@withTlsServer
                }
                val objects = countObjects(OPS) { handshake() }
                println("[allocation gate] server handshake (ours/ours, whole process): $objects objects/handshake (not pinned)")
            }
        }

    /** Objects the process allocated per call of [op]: the median over [ROUNDS] windows of [ops] calls. */
    private suspend fun countObjects(
        ops: Int,
        op: suspend () -> Unit,
    ): Long {
        repeat(3) { repeat(ops) { op() } }
        val interval = GC.regularGCInterval
        val least = GC.minHeapBytes
        val counts = ArrayList<Long>()
        var interrupted = 0
        try {
            GC.regularGCInterval = Duration.INFINITE
            GC.minHeapBytes = HELD_OFF
            GC.collect()
            while (counts.size < ROUNDS) {
                if (interrupted > ROUNDS) fail("windows interrupted by another collection")
                GC.collect()
                val start = lastCollection()
                repeat(ops) { op() }
                GC.collect()
                val end = lastCollection()
                if (end.epoch != start.epoch + 1) {
                    interrupted++
                    continue
                }
                counts += (found(end) - kept(start)) / ops
            }
        } finally {
            GC.minHeapBytes = least
            GC.regularGCInterval = interval
        }
        counts.sort()
        return counts[counts.size / 2]
    }

    private fun lastCollection(): GCInfo = GC.lastGCInfo ?: fail("the collector reported no collection")

    private fun found(info: GCInfo): Long = info.sweepStatistics.values.sumOf { it.sweptCount + it.keptCount }

    private fun kept(info: GCInfo): Long = info.sweepStatistics.values.sumOf { it.keptCount }

    private companion object {
        const val HANDSHAKES = 200
        const val TRIPS = 2000
        const val OPS = 20
        const val ROUNDS = 8
        const val HELD_OFF = 2L shl 30
    }
}
