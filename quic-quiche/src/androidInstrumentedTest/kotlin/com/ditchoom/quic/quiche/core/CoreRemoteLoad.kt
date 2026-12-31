package com.ditchoom.quic.quiche.core

import android.os.Bundle
import android.os.Debug
import android.os.Process
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.address.Dial
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * 64-byte echo round trips from this device to a `RemoteLoadServer`, over M connections each driven by a
 * thread of its own, on the run-to-completion core (shared loops) through `connectQuic`'s block form. Runs only
 * with the `remoteHost` argument; results go to logcat (tag CoreRemoteLoad).
 *
 * Arguments: remoteHost, remotePort, client, counts (default "1,64"), warmupS (3), measureS (10).
 */
@RunWith(AndroidJUnit4::class)
class CoreRemoteLoad {
    private val args = InstrumentationRegistry.getArguments()

    private fun arg(
        name: String,
        default: String,
    ): String = args.getString(name, default)

    @Test
    fun load() {
        val host = arg("remoteHost", "")
        assumeTrue("no remoteHost argument", host.isNotEmpty())
        val port = arg("remotePort", "0").toInt()
        val engine = Engine.valueOf(arg("client", "core").uppercase())
        for (m in arg("counts", "1,64").split(',').map { it.trim().toInt() }) {
            run(engine, host, port, m, arg("warmupS", "3").toLong(), arg("measureS", "10").toLong())
        }
    }

    private enum class Engine { CORE }

    private fun run(
        engine: Engine,
        host: String,
        port: Int,
        m: Int,
        warmupS: Long,
        measureS: Long,
    ) {
        val stop = CompletableDeferred<Unit>()
        val streams =
            List(m) { index ->
                val ready = CompletableDeferred<QuicStream>()
                thread(name = "load-conn-$index", isDaemon = true) {
                    try {
                        recordedBlocking(Dispatchers.IO) {
                            connectQuicOnCore(
                                Dial(host, port),
                                OPTIONS,
                                TransportConfig.Default.leaked(),
                                30.seconds,
                            ) { connection ->
                                ready.complete(connection.open().getOrElse { error("no stream was opened: $it") })
                                stop.await()
                            }.getOrElse { ready.completeExceptionally(IllegalStateException("connection $index did not connect: $it")) }
                        }
                    } catch (t: Throwable) {
                        ready.completeExceptionally(t)
                    }
                }
                ready
            }.map { recordedBlocking { it.await() } }
        try {
            measure(engine, m, streams, warmupS, measureS)
        } finally {
            stop.complete(Unit)
        }
    }

    private fun measure(
        engine: Engine,
        m: Int,
        streams: List<QuicStream>,
        warmupS: Long,
        measureS: Long,
    ) {
        val latencies = Array(m) { LongArray(MAX_SAMPLES) }
        val counts = IntArray(m)
        val startNs = System.nanoTime()
        val warmEnd = startNs + warmupS * NANOS
        val end = warmEnd + measureS * NANOS
        var cpuAtWarmEnd = 0L
        var cpuAtEnd = 0L
        var allocAtWarmEnd = 0L
        var allocAtEnd = 0L
        val sampler =
            thread(isDaemon = true) {
                Thread.sleep(warmupS * 1000)
                cpuAtWarmEnd = Process.getElapsedCpuTime()
                allocAtWarmEnd = javaHeapBytesAllocated()
                Thread.sleep(measureS * 1000)
                cpuAtEnd = Process.getElapsedCpuTime()
                allocAtEnd = javaHeapBytesAllocated()
            }
        val workers =
            streams.mapIndexed { i, stream ->
                thread(name = "load-app-$i") {
                    recordedBlocking {
                        val factory = leakedMemory()
                        val request = factory.allocate(64.bytes)
                        while (true) {
                            val t0 = System.nanoTime()
                            if (t0 >= end) break
                            request.resetForWrite()
                            request.writeByte('E'.code.toByte())
                            repeat(63) { request.writeByte('r'.code.toByte()) }
                            request.resetForRead()
                            stream.send.seam.write(request, policy = Deadline.Within(30.seconds))
                            var got = 0
                            while (got < 64) {
                                val r = stream.receive.seam.read(Deadline.Within(30.seconds)) { got += it.remaining() }
                                r.fold({ }, { error("stream ended after $got of 64 bytes: $it") })
                            }
                            val dt = System.nanoTime() - t0
                            if (t0 >= warmEnd && counts[i] < MAX_SAMPLES) latencies[i][counts[i]++] = dt
                        }
                    }
                }
            }
        workers.forEach { it.join() }
        sampler.join()
        val all = LongArray(counts.sum())
        var at = 0
        for (i in 0 until m) {
            latencies[i].copyInto(all, at, 0, counts[i])
            at += counts[i]
        }
        all.sort()
        val cpuMs = (cpuAtEnd - cpuAtWarmEnd).toDouble()
        report(
            "%-6s M=%3d ops=%d %8.0f op/s p50 %8.1f us p99 %8.1f us cpu %.0f us/op (%.2f cores) java-heap %.0f B/op".format(
                engine.name,
                m,
                all.size,
                all.size / measureS.toDouble(),
                percentileUs(all, 0.50),
                percentileUs(all, 0.99),
                cpuMs * 1000.0 / all.size.coerceAtLeast(1),
                cpuMs / 1000.0 / measureS,
                (allocAtEnd - allocAtWarmEnd).toDouble() / all.size.coerceAtLeast(1),
            ),
        )
    }

    /** The whole process's Java-heap allocation so far, from ART's runtime stats; no per-thread counter exists. */
    private fun javaHeapBytesAllocated(): Long = Debug.getRuntimeStat("art.gc.bytes-allocated").toLong()

    private fun percentileUs(
        sorted: LongArray,
        q: Double,
    ): Double = if (sorted.isEmpty()) Double.NaN else sorted[(sorted.size * q).toInt().coerceAtMost(sorted.size - 1)] / 1000.0

    private fun report(line: String) {
        Log.i(TAG, line)
        val bundle = Bundle()
        bundle.putString(android.app.Instrumentation.REPORT_KEY_STREAMRESULT, "$line\n")
        InstrumentationRegistry.getInstrumentation().sendStatus(0, bundle)
    }

    private companion object {
        const val TAG = "CoreRemoteLoad"
        const val MAX_SAMPLES = 50_000
        const val NANOS = 1_000_000_000L
        val OPTIONS =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("bench")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(10.minutes) as IdleTimeout.After.Made.Ok).timeout)
                .withMigration(ClientMigration.Never)
                .withFlowControl(
                    FlowControl.Default
                        .withInitialMaxData((64L * 1024 * 1024).bytes)
                        .withInitialMaxStreamDataBidiLocal((16L * 1024 * 1024).bytes)
                        .withInitialMaxStreamDataBidiRemote((16L * 1024 * 1024).bytes),
                ).withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(1_000_000u)))
    }
}
