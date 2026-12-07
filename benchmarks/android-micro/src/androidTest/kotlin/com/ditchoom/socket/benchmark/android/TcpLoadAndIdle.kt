package com.ditchoom.socket.benchmark.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.buffer.freeIfNeeded
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.LongAdder

/**
 * The two TCP measurements Microbenchmark cannot take, one class per transport:
 *
 * - **Many connections:** N clients each loop 64-byte round trips for a fixed time. Reports ops/s and process CPU
 *   per op (`Process.getElapsedCpuTime`, which includes the in-process echo server, the same in both arms).
 * - **Idle wakeups:** N connections open and silent while the screen is off. Reports context switches per minute
 *   (every one is a wakeup of that thread) for the whole process and by thread group, and how much of the window
 *   the CPU was awake (uptime / elapsed realtime: 1.0 means the device never suspended). The window ends when the
 *   host sends [IDLE_END_ACTION], so the test itself sets no timer that could wake the device; tcp-ab.sh does that.
 *
 * Every result goes out as an instrumentation status line `TCPAB key=value …` (and to logcat under the tag TCPAB).
 */
abstract class TcpLoadAndIdle(
    private val backend: TcpBackend,
) {
    @Test
    fun many64() = many(64)

    @Test
    fun many128() = many(128)

    /** On a Pixel 10a's 256 MB heap both transports ran out of memory here in the first smoke run; kept to see it. */
    @Test
    fun many256() = many(256)

    /** Idle connections with the screen off; tcp-ab.sh turns the screen off, forces Doze, and ends the window. */
    @Test
    fun idle16() = idle(16)

    /** Many idle connections, for what each holds while it waits on a read (`dumpsys meminfo` from the host). */
    @Test
    fun idle128() = idle(128)

    @Test
    fun idle256() = idle(256)

    /** The same process with no connection, as the floor the idle numbers compare against. */
    @Test
    fun idle0() = idle(0)

    private fun many(connections: Int) {
        val seconds = argument("tcpabSeconds")?.toLong() ?: 6L
        AndroidTcpLoopback(backend, clients = connections).use { loopback ->
            val count = LongAdder()
            val stop = AtomicBoolean(false)
            val start = SystemClock.elapsedRealtimeNanos()
            val cpu0 = Process.getElapsedCpuTime()
            runBlocking(Dispatchers.Default) {
                coroutineScope {
                    loopback.clients.forEach { client ->
                        launch(Dispatchers.IO) {
                            val request = filledBuffer(64)
                            try {
                                while (!stop.get()) {
                                    client.roundTrip(request)
                                    count.increment()
                                }
                            } finally {
                                request.freeIfNeeded()
                            }
                        }
                    }
                    launch {
                        delay(seconds * 1000)
                        stop.set(true)
                    }
                }
            }
            val wallNs = SystemClock.elapsedRealtimeNanos() - start
            val cpuMs = Process.getElapsedCpuTime() - cpu0
            val ops = count.sum().toDouble()
            report(
                "many",
                "conns" to connections,
                "ops_per_s" to "%.0f".format(ops * 1e9 / wallNs),
                "cpu_us_per_op" to "%.2f".format(cpuMs * 1e3 / ops),
                "threads" to Thread.activeCount(),
            )
        }
    }

    private fun idle(connections: Int) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val end = CountDownLatch(1)
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    c: Context,
                    intent: Intent,
                ) = end.countDown()
            }
        val filter = IntentFilter(IDLE_END_ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        try {
            val loopback = if (connections > 0) AndroidTcpLoopback(backend, clients = connections) else null
            try {
                // Each connection does one round trip first, so every transport thread has started and settled.
                loopback?.clients?.forEach { client ->
                    val request = filledBuffer(64)
                    runBlocking { client.roundTrip(request) }
                    request.freeIfNeeded()
                }
                if (connections == 0) backend.select()
                report("idle-ready", "conns" to connections, "package" to context.packageName)
                val before = threadSwitches()
                val up0 = SystemClock.uptimeMillis()
                val real0 = SystemClock.elapsedRealtime()
                check(end.await(2, TimeUnit.HOURS)) { "the host never ended the idle window" }
                val up = SystemClock.uptimeMillis() - up0
                val real = SystemClock.elapsedRealtime() - real0
                val after = threadSwitches()
                val minutes = real / 60_000.0
                val byGroup = sortedMapOf<String, Long>()
                val byName = HashMap<String, Long>()
                after.forEach { (tid, now) ->
                    val was = before[tid]?.switches ?: 0L
                    val delta = now.switches - was
                    if (delta > 0) {
                        byGroup.merge(group(now.name), delta, Long::plus)
                        byName.merge(now.name.replace(' ', '_'), delta, Long::plus)
                    }
                }
                val top =
                    byName.entries
                        .sortedByDescending { it.value }
                        .take(6)
                        .joinToString(",") { "${it.key}:${it.value}" }
                report(
                    "idle",
                    "conns" to connections,
                    "window_s" to real / 1000,
                    "awake_fraction" to "%.3f".format(up.toDouble() / real),
                    "wakeups_per_min" to "%.1f".format(byGroup.values.sum() / minutes),
                    *byGroup.map { (g, n) -> "wpm_$g" to "%.1f".format(n / minutes) }.toTypedArray(),
                    "top_threads" to top,
                )
            } finally {
                loopback?.close()
            }
        } finally {
            context.unregisterReceiver(receiver)
            TcpBackend.reset()
        }
    }

    private class ThreadSwitches(
        val name: String,
        val switches: Long,
    )

    /** voluntary + involuntary context switches of every thread of this process, by tid. */
    private fun threadSwitches(): Map<String, ThreadSwitches> =
        File("/proc/self/task")
            .listFiles()
            .orEmpty()
            .mapNotNull { task ->
                try {
                    val status = File(task, "status").readLines()
                    val name = status.first { it.startsWith("Name:") }.substringAfter(':').trim()
                    val switches =
                        status
                            .filter { it.startsWith("voluntary_ctxt_switches") || it.startsWith("nonvoluntary_ctxt_switches") }
                            .sumOf { it.substringAfter(':').trim().toLong() }
                    task.name to ThreadSwitches(name, switches)
                } catch (_: Exception) {
                    null // The thread ended between the listing and the read.
                }
            }.toMap()

    /** Thread names folded to a group: the owned loops, NIO2's pool, the coroutine pools, the runtime, the rest. */
    private fun group(name: String): String =
        when {
            name.startsWith("socket-loop") -> "loop"
            name.startsWith("Innocuous") || name.startsWith("pool-") || name.contains("AsynchronousChannel", true) -> "nio2"
            name.startsWith("DefaultDispatch") -> "coroutines"
            name in RUNTIME_THREADS ||
                name.startsWith(
                    "HeapTaskDaemon",
                ) ||
                name.startsWith("binder:") ||
                name.startsWith("Jit") -> "runtime"
            else -> "other"
        }

    private fun argument(name: String): String? = InstrumentationRegistry.getArguments().getString(name)

    private fun report(
        what: String,
        vararg values: Pair<String, Any>,
    ) {
        val line = "TCPAB what=$what backend=${backend.name.lowercase()} " + values.joinToString(" ") { (k, v) -> "$k=$v" }
        Log.i("TCPAB", line)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("tcpab", line) })
    }

    companion object {
        const val IDLE_END_ACTION = "com.ditchoom.socket.benchmark.android.IDLE_END"
        private val RUNTIME_THREADS =
            setOf(
                "Signal Catcher",
                "perfetto_hprof_",
                "ADB-JDWP Connec",
                "ReferenceQueueD",
                "FinalizerDaemon",
                "FinalizerWatchd",
                "Profile Saver",
            )
    }
}

@RunWith(AndroidJUnit4::class)
class Nio2TcpLoadAndIdle : TcpLoadAndIdle(TcpBackend.Nio2)

@RunWith(AndroidJUnit4::class)
class LoopTcpLoadAndIdle : TcpLoadAndIdle(TcpBackend.Loop)
