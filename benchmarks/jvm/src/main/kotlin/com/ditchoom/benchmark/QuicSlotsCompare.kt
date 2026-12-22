@file:OptIn(InternalSocketApi::class, InternalIoApi::class, InternalQuicApi::class)

package com.ditchoom.benchmark

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.read
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.minutes

/**
 * SCRATCH FOR THE RECEIVE-SLOTS MEASUREMENT (alpha12), not a permanent benchmark: how many datagrams a connected client socket takes from
 * the kernel in one batch (`SCRATCH_SLOTS`, read in `link/LinkBatchIo.kt`, which carries the same marker) changes what a bulk download costs.
 * One command:
 *
 *   ./gradlew :benchmark-jvm:quicSlotsCompare [-PslotsArgs="<rounds=6> <MiB=256> <slot counts=64,16,8>"]
 *
 * It measures only on a quiet machine ([QuietMachine], refuses above 10% foreign load, exit 75) and ends with VALID or NOT VALID. Each round runs
 * every slot count in a JVM of its own (the count is read once, when a socket is made), the order rotating with the round; each JVM downloads
 * [MiB] MiB on ONE stream and then the same bytes on 16 streams at once, and prints Mbit/s. A row shows the median of the rounds and, in
 * brackets, the smallest and the largest, and the median of the per-round ratio to the first count. Choose the smallest count whose ratio is
 * within the noise of the first, on both rows.
 */
fun main(args: Array<String>) {
    if (args.firstOrNull() == CHILD) {
        child(args[1].toInt())
        return
    }
    val rounds = args.getOrElse(0) { "6" }.toInt()
    val mib = args.getOrElse(1) { "256" }.toInt()
    val counts = args.getOrElse(2) { "64,16,8" }.split(',').map { it.toInt() }
    val machine = QuietMachine()
    machine.requireQuiet()
    val results = counts.associateWith { ArrayList<Pair<Double, Double>>() }
    val others = ArrayList<Double>()
    repeat(rounds) { round ->
        // Rotated, so no count is always first (the machine warms and drifts through a round).
        val order = counts.drop(round % counts.size) + counts.take(round % counts.size)
        machine.mark()
        for (slots in order) results.getValue(slots).add(runChild(slots, mib, machine))
        others.add(machine.othersSinceMark())
    }
    println(
        "java ${System.getProperty(
            "java.version",
        )}, $rounds rounds, $mib MiB, Mbit/s: median [min..max] and median ratio to ${counts.first()} slots",
    )
    val base = results.getValue(counts.first())
    for ((slots, all) in results) {
        for ((name, pick) in listOf<Pair<String, (Pair<Double, Double>) -> Double>>(
            "1 stream" to { it.first },
            "16 streams" to { it.second },
        )) {
            val values = all.map(pick)
            val ratios = all.indices.map { pick(all[it]) / pick(base[it]) }
            println("%3d slots  %-10s %s  ratio %.3f".format(slots, name, spread(values), median(ratios)))
        }
    }
    println("cores other programs used, by round: ${others.joinToString(" ") { "%.1f".format(it) }}")
    val disturbed = others.count { it > machine.quietCores }
    println(if (disturbed == 0) "VALID: quiet in every round" else "NOT VALID: $disturbed of ${others.size} rounds were disturbed")
}

private const val CHILD = "child"

private fun runChild(
    slots: Int,
    mib: Int,
    machine: QuietMachine,
): Pair<Double, Double> {
    val java = System.getProperty("java.home") + "/bin/java"
    val forwarded = ManagementFactory.getRuntimeMXBean().inputArguments
    val command =
        listOf(java) + forwarded +
            listOf("-cp", System.getProperty("java.class.path"), "com.ditchoom.benchmark.QuicSlotsCompareKt", CHILD, mib.toString())
    val builder = ProcessBuilder(command).redirectErrorStream(true)
    builder.environment()["SCRATCH_SLOTS"] = slots.toString()
    val process = builder.start()
    machine.watch(process)
    val out = process.inputStream.bufferedReader().readLines()
    check(process.waitFor(5, TimeUnit.MINUTES) && process.exitValue() == 0) { "the $slots-slot run failed:\n${out.joinToString("\n")}" }
    val line = out.lastOrNull { it.startsWith("RESULT ") } ?: error("the $slots-slot run printed no result:\n${out.joinToString("\n")}")
    val (one, many) = line.removePrefix("RESULT ").split(' ').map { it.toDouble() }
    return one to many
}

private fun median(values: List<Double>): Double {
    val v = values.sorted()
    return (v[(v.size - 1) / 2] + v[v.size / 2]) / 2
}

private fun spread(values: List<Double>): String = "%,.0f [%,.0f..%,.0f]".format(median(values), values.min(), values.max())

private const val CHUNK = 64 * 1024
private const val PARALLEL = 16
private const val MEASURED_ROUNDS = 4

/** The child: a server and a client in this JVM; one stream, then [PARALLEL] streams at once, the same bytes in all. Prints `RESULT <one> <many>`. */
private fun child(mib: Int) {
    val total = mib.toLong() * 1024 * 1024
    val ready = CompletableDeferred<Int>()
    val stop = CompletableDeferred<Unit>()
    // Set by the client before each round: how many bytes each stream is answered with.
    val perStream = AtomicLong(total)
    thread(name = "slots-server", isDaemon = true) {
        runBlocking(Dispatchers.IO) {
            bindQuic(Quiche, BindTo.loopback(LocalPort.Ephemeral), QuicLoopback.ALPN, loopbackTls(), QuicLoopback.OPTIONS) {
                val listener = this
                val job =
                    launch {
                        listener.serve {
                            handleStreams {
                                val incoming = this
                                if (incoming is QuicStream) {
                                    incoming.receive.read(
                                        com.ditchoom.io.Deadline
                                            .Within(10.minutes),
                                    ) { skip() }
                                    val chunk = BufferPool.io.allocate(CHUNK.bytes)
                                    repeat(CHUNK) { chunk.writeByte('D'.code.toByte()) }
                                    var left = perStream.get()
                                    while (left > 0) {
                                        chunk.position(0)
                                        chunk.setLimit(minOf(left, CHUNK.toLong()).toInt())
                                        incoming.send.writeBounded(chunk)
                                        left -= CHUNK
                                    }
                                    incoming.send.closeWrite()
                                    chunk.freeIfNeeded()
                                }
                            }
                        }
                    }
                ready.complete(listener.port.number)
                stop.await()
                job.cancel()
            }
        }
    }
    val port = runBlocking { ready.await() }
    val ones = ArrayList<Double>()
    val manys = ArrayList<Double>()
    runBlocking(Dispatchers.IO) {
        connectQuic(
            Quiche,
            Dial("127.0.0.1", port),
            QuicLoopback.ALPN,
            QuicLoopback.OPTIONS,
            TransportConfig.Default.withConnectTimeout(IO_TIMEOUT),
        ) {
            val connection = this

            suspend fun download(streams: Int): Double {
                perStream.set(total / streams)
                val start = System.nanoTime()
                val got =
                    coroutineScope {
                        List(streams) {
                            async {
                                connection
                                    .openStream {
                                        val one = connection.bufferFactory.allocate(1.bytes)
                                        one.writeByte('G'.code.toByte())
                                        one.resetForRead()
                                        send.writeBounded(one)
                                        send.closeWrite()
                                        one.freeIfNeeded()
                                        receive.readToEnd()
                                    }.getOrElse { error("no stream was opened: $it") }
                            }
                        }.awaitAll().sumOf { it.toLong() }
                    }
                check(got == (total / streams) * streams) { "$got bytes arrived of ${(total / streams) * streams}" }
                return got * 8.0 / 1e6 / ((System.nanoTime() - start) / 1e9)
            }
            // Warm-up, thrown away, for both shapes.
            download(1)
            download(PARALLEL)
            repeat(MEASURED_ROUNDS) {
                ones.add(download(1))
                manys.add(download(PARALLEL))
            }
            stop.complete(Unit)
        }.getOrElse { error("the client did not connect: $it") }
    }
    println("RESULT %.1f %.1f".format(median(ones), median(manys)))
    System.exit(0)
}
