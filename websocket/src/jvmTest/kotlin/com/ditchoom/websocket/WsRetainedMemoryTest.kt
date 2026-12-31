package com.ditchoom.websocket

import com.ditchoom.address.Dial
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.transport
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * What the client keeps for a WebSocket connection that is open and idle: live heap and direct memory after a collection, as the slope between
 * [few] and [many] connections held open at the same time, so what the process holds before the first connection (loops, pools, class loading)
 * is no part of it. The other end is a JVM of its own ([WsRetainedPeer]: handshake, then silence), so the numbers belong to the client. After all are
 * closed the direct memory is read before and after a forced collection. Runs only when `WSR_REPORT` names a directory; env WSR_FEW, WSR_MANY.
 */
class WsRetainedMemoryTest {
    private val direct = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java).first { it.name == "direct" }
    private val few = (System.getenv("WSR_FEW") ?: "100").toInt()
    private val many = (System.getenv("WSR_MANY") ?: "1000").toInt()

    @Test
    fun noCompression() = case("ws-no-deflate", WsRequest("127.0.0.1", "/").withCompression(WsCompression.Off))

    @Test
    fun deflateKeptWindows() = case("ws-deflate-kept", WsRequest("127.0.0.1", "/").withCompression(PerMessageDeflate.Default))

    @Test
    fun deflateResetWindows() =
        case(
            "ws-deflate-reset",
            WsRequest("127.0.0.1", "/").withCompression(PerMessageDeflate.Default.withClient(Takeover.Reset).withServer(Takeover.Reset)),
        )

    private class Sample(
        val heap: Long,
        val direct: Long,
        val directCount: Long,
        val rssKb: Long,
    )

    private fun settled(): Sample {
        repeat(3) {
            System.gc()
            Thread.sleep(300)
        }
        return raw()
    }

    private fun raw(): Sample {
        val rt = Runtime.getRuntime()
        val pid = ProcessHandle.current().pid()
        val rss =
            ProcessBuilder("ps", "-o", "rss=", "-p", "$pid")
                .start()
                .inputStream
                .bufferedReader()
                .readText()
                .trim()
                .toLongOrNull() ?: -1
        return Sample(rt.totalMemory() - rt.freeMemory(), direct.memoryUsed, direct.count, rss)
    }

    private fun histogram(): Map<String, Pair<Long, Long>> {
        val pid = ProcessHandle.current().pid()
        val out =
            ProcessBuilder(
                "jcmd",
                "$pid",
                "GC.class_histogram",
            ).redirectErrorStream(true).start().inputStream.bufferedReader().readLines()
        return out
            .mapNotNull { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size >= 4 && parts[0].endsWith(":")) parts[3] to (parts[1].toLong() to parts[2].toLong()) else null
            }.toMap()
    }

    private fun case(
        name: String,
        request: WsRequest,
        upgrade: Boolean = true,
    ) {
        val report = System.getenv("WSR_REPORT") ?: return println("WsRetainedMemoryTest SKIPPED: set WSR_REPORT")
        val dir = File(report).also { it.mkdirs() }
        val peer =
            ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").path,
                "-Xmx512m",
                "-cp",
                System.getProperty("java.class.path"),
                "com.ditchoom.websocket.WsRetainedPeer",
                if (upgrade) "ws" else "hold",
            ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val port =
                peer.inputStream
                    .bufferedReader()
                    .readLine()
                    .removePrefix("PORT ")
                    .toInt()
            val audit = Audit(TransportConfig.Default.bufferFactory)
            val transport =
                TcpConnection.transport(
                    Dial("127.0.0.1", port),
                    ClientTls.Plaintext,
                    options = TcpOptions.Default,
                    config = TransportConfig.Default.withBufferFactory(audit),
                )
            val up = AtomicInteger(0)
            val scope = CoroutineScope(Dispatchers.Default)
            val jobs = ArrayList<Job>()

            fun open(count: Int) {
                repeat(count) {
                    jobs +=
                        scope.launch {
                            if (upgrade) {
                                WebSocket.connect(
                                    transport,
                                    request.copyPath("/"),
                                    WsCloseCode.Decoder,
                                    WebSocket.DefaultLimits,
                                ) { _ ->
                                    up.incrementAndGet()
                                    awaitCancellation()
                                }
                            } else {
                                up.incrementAndGet()
                                awaitCancellation()
                            }
                        }
                }
            }

            fun waitFor(total: Int) =
                runBlocking {
                    var waited = 0
                    while (up.get() < total && waited < 120) {
                        delay(1.seconds)
                        waited++
                    }
                    check(up.get() >= total) { "only ${up.get()} of $total connections came up" }
                }
            open(40)
            waitFor(40)
            runBlocking { jobs.forEach { it.cancelAndJoin() } }
            jobs.clear()
            up.set(0)
            val base = settled()
            val h0 = histogram()
            open(few)
            waitFor(few)
            Thread.sleep(1500)
            val atFew = settled()
            val h1 = histogram()
            open(many - few)
            waitFor(many)
            Thread.sleep(1500)
            val atMany = settled()
            val h2 = histogram()
            val live = audit.report(many)
            val span = (many - few).toDouble()
            runBlocking { jobs.forEach { it.cancelAndJoin() } }
            Thread.sleep(2000)
            val closedRaw = raw()
            val closedGc = settled()
            val top =
                h2.entries
                    .map { (k, v) -> Triple(k, (v.second - (h1[k]?.second ?: 0)) / span, (v.first - (h1[k]?.first ?: 0)) / span) }
                    .sortedByDescending { it.second }
                    .take(14)
            val text =
                buildString {
                    appendLine(
                        "WSRETAINED $name per idle connection, slope $few->$many (client side): heap %.0f B, direct %.0f B, direct buffers %.2f, rss %.0f B"
                            .format(
                                (atMany.heap - atFew.heap) / span,
                                (atMany.direct - atFew.direct) / span,
                                (atMany.directCount - atFew.directCount) / span,
                                (atMany.rssKb - atFew.rssKb) * 1024 / span,
                            ),
                    )
                    appendLine(
                        "  first $few from baseline: heap %.0f B, direct %.0f B".format(
                            (atFew.heap - base.heap) / few.toDouble(),
                            (atFew.direct - base.direct) / few.toDouble(),
                        ),
                    )
                    appendLine(
                        "  after all $many closed: direct before a collection ${closedRaw.direct - base.direct} B over baseline (${closedRaw.directCount - base.directCount} buffers), after: ${closedGc.direct - base.direct} B (${closedGc.directCount - base.directCount} buffers); heap after collection ${closedGc.heap - base.heap} B over baseline",
                    )
                    appendLine("  live buffers from the injected factory with $many open, by allocation site (per connection):")
                    appendLine(live)
                    appendLine("  largest holders by class, bytes per connection (instances per connection):")
                    for ((k, b, n) in top) appendLine("    %.0f B (%.2f) %s".format(b, n, k))
                }
            println(text)
            File(dir, "$name.txt").writeText(text)
        } finally {
            peer.destroyForcibly()
            peer.waitFor()
        }
    }

    private fun WsRequest.copyPath(path: String): WsRequest = this
}

/** The other end: a handshake and then silence, in a JVM of its own. `hold` accepts and holds the sockets without answering. */
object WsRetainedPeer {
    @JvmStatic
    fun main(args: Array<String>) {
        val upgrade = args.firstOrNull() == "ws"
        val server = ServerSocket(0, 4096)
        println("PORT ${server.localPort}")
        System.out.flush()
        val held = ArrayList<java.net.Socket>()
        while (true) {
            val socket = server.accept()
            synchronized(held) { held += socket }
            if (!upgrade) continue
            Thread {
                val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val headers = HashMap<String, String>()
                input.readLine()
                while (true) {
                    val line = input.readLine() ?: return@Thread
                    if (line.isEmpty()) break
                    val i = line.indexOf(':')
                    headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
                }
                val accept =
                    Base64.getEncoder().encodeToString(
                        MessageDigest.getInstance("SHA-1").digest(
                            (
                                headers.getValue("sec-websocket-key") +
                                    "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
                            ).toByteArray(),
                        ),
                    )
                val offer = headers["sec-websocket-extensions"]
                val extensions =
                    if (offer == null) {
                        ""
                    } else {
                        val flags = offer.split(';').map { it.trim() }.filter { it.endsWith("no_context_takeover") }
                        "Sec-WebSocket-Extensions: " + (listOf("permessage-deflate") + flags).joinToString("; ") + "\r\n"
                    }
                socket.getOutputStream().apply {
                    write(
                        "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n$extensions\r\n"
                            .toByteArray(),
                    )
                    flush()
                }
            }.apply { isDaemon = true }.start()
        }
    }
}

class Audit(
    private val inner: com.ditchoom.buffer.BufferFactory,
) : com.ditchoom.buffer.BufferFactory {
    class Live(
        val site: String,
        val size: Long,
    )

    val live = java.util.concurrent.ConcurrentHashMap<Any, Live>()
    override val allocatesNativeMemory: Boolean get() = inner.allocatesNativeMemory

    override fun allocate(
        size: com.ditchoom.buffer.ByteCount,
        byteOrder: com.ditchoom.buffer.ByteOrder,
    ): com.ditchoom.buffer.PlatformBuffer {
        val b = inner.allocate(size, byteOrder)
        val site =
            Throwable()
                .stackTrace
                .asSequence()
                .drop(2)
                .filter { !it.className.startsWith("com.ditchoom.buffer") }
                .take(5)
                .joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
        val counted = Counted(b, this)
        live[counted] = Live(site, size.inWholeBytes)
        return counted
    }

    @Suppress("NoByteArrayInProd")
    override fun wrap(
        array: ByteArray,
        byteOrder: com.ditchoom.buffer.ByteOrder,
    ): com.ditchoom.buffer.PlatformBuffer = inner.wrap(array, byteOrder)

    class Counted(
        val inner: com.ditchoom.buffer.PlatformBuffer,
        val owner: Audit,
    ) : com.ditchoom.buffer.PlatformBuffer by inner,
        com.ditchoom.buffer.BufferWrapper {
        override fun wrapped(): com.ditchoom.buffer.PlatformBuffer = inner

        override fun freeNativeMemory() {
            owner.live.remove(this)
            inner.freeNativeMemory()
        }
    }

    fun report(connections: Int): String =
        live.values
            .groupBy { it.site }
            .entries
            .sortedByDescending { e -> e.value.sumOf { it.size } }
            .take(6)
            .joinToString("\n") { (site, all) ->
                "    %.2f buffers, %d B per connection at %s".format(
                    all.size / connections.toDouble(),
                    all.sumOf { it.size } / connections,
                    site,
                )
            }
}
