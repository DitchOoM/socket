package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.NativeFootprintMeter
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.settleAndCollect
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.ForeignPeer)

/**
 * The server of [IdleConnectionMemoryTests], in a JVM of its own whose heap is fixed and touched from the start, so its
 * resident set moves only with native memory and its heap holds nothing of the clients'. Each connection it accepts is
 * handled by a [acceptEachStream] that waits for its next stream. It prints [PORT] and its port; each `measure <n>` line
 * waits until it has offered n connections, lets them settle, collects, prints its live heap's largest classes, one
 * [CLASS] line each, then [MEASURED] with its heap in use, its resident set in KiB, and what the core holds from a
 * counting factory (0 when the first argument is not `counting`). End of stdin closes it.
 */
internal object IdleServerChild {
    const val PORT = "idle-server: port"
    const val MEASURED = "idle-server: measured"
    const val CLASS = "idle-server: class"

    /** Long enough that no connection idles out while the test measures. */
    val OPTIONS = coreTestOptions.withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)

    /** The child's heap: fixed and touched from the start. */
    val HEAP_OPTIONS = listOf("-Xms256m", "-Xmx256m", "-XX:+AlwaysPreTouch")

    @JvmStatic
    fun main(args: Array<String>) {
        // Dies with the test: a JVM whose parent is gone has no one to serve.
        ProcessHandle.current().parent().ifPresent { parent -> parent.onExit().thenRun { Runtime.getRuntime().halt(2) } }
        val counted = FreeCountingFactory(BufferPool.io, setOf(FreeCountingFactory.Site.Core))
        val factory = if (args.firstOrNull() == "counting") counted else BufferPool.io
        val offered = AtomicLong()
        val meter = NativeFootprintMeter.forThisProcess()
        recordedBlocking {
            withCoreServer(realClock, options = OPTIONS.forServer(), factory = factory, onConnection = { connection ->
                offered.incrementAndGet()
                connection.acceptEachStream { it.close() }
            }) { server ->
                println("$PORT ${server.port}")
                val input = System.`in`.bufferedReader()
                while (true) {
                    val line = runInterruptible(Dispatchers.IO) { input.readLine() } ?: break
                    val expected = line.removePrefix("measure ").toLong()
                    withTimeout(60.seconds) { while (offered.get() < expected) delay(10.milliseconds) }
                    // Session tickets and acknowledgements arrive after the handshake.
                    delay(500.milliseconds)
                    runInterruptible(Dispatchers.IO) { settleAndCollect() }
                    val heap = ManagementFactory.getMemoryMXBean().heapMemoryUsage.used
                    // Read after the heap, and kept by nobody: the test takes the difference of two readings.
                    histogram().forEach { (type, bytes) -> println("$CLASS $bytes $type") }
                    println("$MEASURED $heap ${meter.residentKb()} ${counted.heldBytes()}")
                }
            }
        }
        exitProcess(0)
    }
}

/** The live heap's largest classes, in bytes, as a full collection's class histogram reads it. */
private fun histogram(): List<Pair<String, Long>> {
    val text =
        ManagementFactory.getPlatformMBeanServer().invoke(
            javax.management.ObjectName("com.sun.management:type=DiagnosticCommand"),
            "gcClassHistogram",
            arrayOf<Any>(emptyArray<String>()),
            arrayOf(Array<String>::class.java.name),
        ) as String
    // "   1:   12345   678900  com.example.Type (module)"
    return text
        .lineSequence()
        .map { it.trim().split(Regex("\\s+")) }
        .filter { it.size >= 4 && it[0].endsWith(":") }
        .map { it[3] to it[2].toLong() }
        .take(CLASSES_SHOWN)
        .toList()
}

private const val CLASSES_SHOWN = 400

/** One reading of [IdleServerChild]: its heap in use, its resident set, and what its core holds from its factory. */
internal class ServerReading(
    val heap: Long,
    val residentKb: Long,
    val factory: Long,
    /** The live heap's largest classes, in bytes. */
    val classes: Map<String, Long>,
)

/** A running [IdleServerChild]. */
internal class IdleServer private constructor(
    private val process: Process,
) : AutoCloseable {
    private val lines = Channel<String>(Channel.UNLIMITED)

    init {
        Thread({
            process.inputReader().useLines { all ->
                all.forEach { line ->
                    if (!line.startsWith("idle-server:")) println("[idle server] $line")
                    lines.trySend(line)
                }
            }
            lines.close()
        }, "idle-server-output").apply { isDaemon = true }.start()
    }

    /** The line that starts with [marker], without it. */
    private suspend fun after(
        marker: String,
        within: Duration = 90.seconds,
    ): String =
        withTimeout(within) {
            var line = lines.receive()
            while (!line.startsWith(marker)) line = lines.receive()
            line.removePrefix(marker).trim()
        }

    /** The port the server listens on. */
    suspend fun port(): Int = after(IdleServerChild.PORT).toInt()

    /** Reads the server once it has offered [connections] and they settled. */
    suspend fun measure(connections: Int): ServerReading {
        process.outputWriter().apply {
            write("measure $connections\n")
            flush()
        }
        val classes = HashMap<String, Long>()
        while (true) {
            val line = after("idle-server:")
            if (line.startsWith("class ")) {
                val (bytes, type) = line.removePrefix("class ").split(' ', limit = 2)
                classes[type] = bytes.toLong()
                continue
            }
            val (heap, resident, factory) = line.removePrefix("measured ").split(' ').map { it.toLong() }
            return ServerReading(heap, resident, factory, classes)
        }
    }

    override fun close() {
        // swallowed-cause-ok: best-effort close in cleanup; what the test asserts has already been read
        runCatching { process.outputStream.close() }
        if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
    }

    companion object {
        /** Starts a server child, counting what its core holds from its factory when [counting]. */
        fun start(counting: Counting): IdleServer {
            val options =
                ManagementFactory.getRuntimeMXBean().inputArguments.filter {
                    it.startsWith("--enable-native-access") || it.startsWith("--add-opens")
                }
            val java = File(System.getProperty("java.home"), "bin/java").path
            val command =
                listOf(java) + options + IdleServerChild.HEAP_OPTIONS +
                    listOf("-cp", System.getProperty("java.class.path"), IdleServerChild::class.java.name, counting.argument)
            return IdleServer(ProcessBuilder(command).redirectErrorStream(true).start())
        }
    }

    /** Whether the child counts what its core holds from its factory: counting keeps a record of each buffer on the heap. */
    enum class Counting(
        val argument: String,
    ) {
        On("counting"),
        Off("plain"),
    }
}
