@file:OptIn(
    com.ditchoom.http.ExperimentalHttpApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.http.client.HttpBindingApi::class,
)

package com.ditchoom.benchmark

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.http.Method
import com.ditchoom.http.client.Authority
import com.ditchoom.http.client.Http
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.PieceDelivery
import com.ditchoom.http.client.Route
import com.ditchoom.http.client.http
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import com.ditchoom.address.Dial

/**
 * The consumer [Http] client's cost per request against an external HTTP/1.1 server, driven as the Android Cronet
 * comparison drives it: `runBlocking(Dispatchers.Default)`, C coroutines each looping `begin(route)`, the path,
 * `receiveEach`. Prints requests per second, p50/p99 and this process's CPU (and bytes allocated) per request.
 *
 *   java -cp <runtime classpath> com.ditchoom.benchmark.HttpRequestLoadKt <host> <port> <path> [c=1] [warm s=3] [measure s=10] [rounds=1]
 *
 * `-Dhrl.count=true` runs the caller and the pool on a
 * dispatcher that counts its dispatches (a thread hop each), printed per request as `hops`. `-Dhrl.pool=single` pumps the
 * connections on one thread of their own instead of `Dispatchers.Default` (`HttpSettings.dispatcher`); `-Dhrl.caller`
 * (`default`, `single`, or `pool` for the pool's) is where the calling coroutines run; `-Dhrl.delivery=connection`
 * hands the pieces over on the connection's thread (`PieceDelivery.ConnectionThread`).
 */
fun main(args: Array<String>) {
    val host = args[0]
    val port = args[1].toInt()
    val path = args[2]
    val concurrency = args.getOrElse(3) { "1" }.toInt()
    val warmS = args.getOrElse(4) { "3" }.toLong()
    val measureS = args.getOrElse(5) { "10" }.toLong()
    val rounds = args.getOrElse(6) { "1" }.toInt()

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun named(which: String?): CoroutineDispatcher =
        when (which) {
            null, "default" -> Dispatchers.Default
            "single" -> kotlinx.coroutines.newSingleThreadContext("hrl-${System.nanoTime()}")
            "lp1" -> Dispatchers.Default.limitedParallelism(1)
            "lp2" -> Dispatchers.Default.limitedParallelism(2)
            else -> error("default or single, not $which")
        }
    val count = System.getProperty("hrl.count") == "true"
    val poolCounting = CountingDispatcher(named(System.getProperty("hrl.pool")))
    val pool: CoroutineDispatcher = if (count) poolCounting else poolCounting.inner
    val callerCounting =
        if (System.getProperty("hrl.caller") ==
            "pool"
        ) {
            poolCounting
        } else {
            CountingDispatcher(named(System.getProperty("hrl.caller")))
        }
    val caller: CoroutineDispatcher = if (count) callerCounting else callerCounting.inner
    val http =
        ConnectionScope(CoroutineScope(SupervisorJob())).http(
            TcpConnection.transport(Dial(host, port), TransportConfig.Default.withIo(IoTuning.Default.withNoDelay())),
            Authority(if (':' in host) "[$host]:$port" else "$host:$port"),
            BufferFactory.Default,
            HttpSettings.Default.withDispatcher(pool),
        )
    val route = Route(Method.Get, ReplaySafety.Safe)
    val onConnection = System.getProperty("hrl.delivery") == "connection"
    val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
    val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    suspend fun get(): Long {
        var total = 0L
        val ex = http.begin(route)
        ex.path(path)
        val result =
            if (onConnection) {
                ex.readEach(PieceDelivery.ConnectionThread { total += it.remaining() })
            } else {
                ex.readEach { total += it.remaining() }
            }
        check(result == Outcome.Ok) { "GET: $result" }
        return total
    }

    repeat(rounds) { round ->
        val perWorker = 2_000_000 / concurrency
        val samples = Array(concurrency) { LongArray(perWorker) }
        val counts = IntArray(concurrency)
        val start = System.nanoTime()
        val measureFrom = start + warmS * 1_000_000_000
        val end = measureFrom + measureS * 1_000_000_000
        var cpu0 = 0L
        var alloc0 = 0L
        var hops0 = 0L
        var bytes = 0L
        val marker =
            Thread {
                Thread.sleep(warmS * 1000)
                cpu0 = os.processCpuTime
                alloc0 = threads.totalThreadAllocatedBytes
                hops0 = poolCounting.count.get() + if (callerCounting === poolCounting) 0 else callerCounting.count.get()
            }
        marker.start()
        runBlocking(caller) {
            repeat(concurrency) { i ->
                launch {
                    while (true) {
                        val t0 = System.nanoTime()
                        if (t0 >= end) break
                        val n = get()
                        val t1 = System.nanoTime()
                        if (t0 >= measureFrom && counts[i] < perWorker) {
                            samples[i][counts[i]++] = t1 - t0
                            if (i == 0) bytes += n
                        }
                    }
                }
            }
        }
        val cpu = os.processCpuTime - cpu0
        val alloc = threads.totalThreadAllocatedBytes - alloc0
        val hops = poolCounting.count.get() + (if (callerCounting === poolCounting) 0 else callerCounting.count.get()) - hops0
        marker.join()
        val all = LongArray(counts.sum())
        var at = 0
        for (i in 0 until concurrency) {
            samples[i].copyInto(all, at, 0, counts[i])
            at += counts[i]
        }
        all.sort()
        val n = all.size.coerceAtLeast(1)
        println(
            "HRL round=%d c=%d n=%d rps=%.0f p50us=%.1f p99us=%.1f cpuUsPerReq=%.1f allocBPerReq=%d cpuMsPerMiB=%.3f cores=%.2f hops=%.2f"
                .format(
                    round,
                    concurrency,
                    all.size,
                    all.size / measureS.toDouble(),
                    all[(n / 2).coerceAtMost(n - 1)] / 1000.0,
                    all[(n * 99 / 100).coerceAtMost(n - 1)] / 1000.0,
                    cpu / 1000.0 / n,
                    alloc / n,
                    if (concurrency == 1 && bytes > 0) cpu / 1e6 / (bytes / 1048576.0) else 0.0,
                    cpu / 1e9 / measureS,
                    hops.toDouble() / n,
                ),
        )
    }
    runBlocking { http.shutdown(Shutdown.Immediate) }
}

/** [inner], counting every dispatch: each is a hand-off to another turn of the scheduler, often another thread. */
private class CountingDispatcher(
    val inner: CoroutineDispatcher,
) : CoroutineDispatcher() {
    val count = AtomicLong()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        count.incrementAndGet()
        inner.dispatch(context, block)
    }
}
