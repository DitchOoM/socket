@file:OptIn(ExperimentalMultipathApi::class)

package com.ditchoom.quic.quiche.retained

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.outcome.End
import com.ditchoom.quic.AcceptQueueLength
import com.ditchoom.quic.ExperimentalMultipathApi
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicMultipath
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.edge.StreamInbox
import com.ditchoom.quic.quiche.echoConnection
import com.ditchoom.quic.quiche.retained.QuicRetainedPeer.SEVERAL
import com.ditchoom.quic.quiche.serveQuic
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.evidence.PerfEvidence
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes

/**
 * What the library RETAINS for an idle QUIC connection (connected, one byte echoed on a stream, the stream finished): the
 * live heap and the native memory ([MallocInUse]: the pool's, quiche's and BoringSSL's) as a slope between [FEW] and [MANY]
 * connections. One side is in this JVM, the other in a JVM of its own. The server is one UDP
 * socket for every client; each client connection opens a UDP socket of its own. Run by `:quic-quiche:retainedMemoryTest`.
 * The method and the gates are those of the TCP `RetainedMemoryTest`.
 *
 * The cases measure without the flight evidence the test harness keeps in every other test ([asAnApp]): with it a connection's operation
 * trail is 256 stages (10 KB) instead of the 64 (2.6 KB) an app's has, which adds 7.6 KB to the client's idle connection
 * (49,161 against 41,510 B at 1,000 to 4,000 connections) and as much to a server's.
 */
class QuicRetainedMemoryTest {
    private val few = Integer.getInteger("retained.few", FEW)
    private val many = Integer.getInteger("retained.many", MANY)
    private val gated = few == FEW && many == MANY

    /**
     * Runs [body] with the flight evidence the test harness keeps released: the gates are what a connection holds in an app, and a
     * connection made while evidence is kept has a 256-stage operation trail (10 KB) where an app's has 64.
     */
    private fun <T> asAnApp(body: suspend CoroutineScope.() -> T): T =
        recordedBlocking {
            FlightEvidence.release()
            body()
        }

    private fun certPath(name: String): String =
        File(
            this::class.java.classLoader
                .getResource("certs/$name")!!
                .toURI(),
        ).absolutePath

    private class Peer(
        mainClass: String,
        vararg args: String,
    ) : AutoCloseable {
        val process: Process =
            ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").path,
                "-Xmx1g",
                "-cp",
                System.getProperty("java.class.path"),
                "--enable-native-access=ALL-UNNAMED",
                mainClass,
                *args,
            ).redirectErrorStream(true).also { it.environment().putAll(System.getenv()) }.start()
        private val out = BufferedReader(InputStreamReader(process.inputStream))
        private val commands = process.outputStream.bufferedWriter()

        /** The peer's next line, skipping its log lines before the first of [prefixes]. */
        fun line(vararg prefixes: String): String {
            while (true) {
                val text =
                    CompletableFuture.supplyAsync { out.readLine() }.get(LINE_TIMEOUT_SECONDS, TimeUnit.SECONDS) ?: fail("the peer ended")
                check(!text.startsWith("FAIL")) { "the peer failed: $text" }
                if (prefixes.any { text.startsWith(it) }) return text
            }
        }

        fun command(text: String) {
            commands.write(text)
            commands.newLine()
            commands.flush()
        }

        val pid: Long get() = process.pid()

        override fun close() {
            process.destroyForcibly()
            process.waitFor()
        }
    }

    @Test
    fun quicClientIdle() =
        asAnApp {
            Peer("com.ditchoom.quic.quiche.retained.QuicRetainedPeer", "serve", certPath("cert.crt"), certPath("cert.key")).use { peer ->
                val port =
                    peer
                        .line("READY port=")
                        .removePrefix("READY port=")
                        .trim()
                        .toInt()
                val held = ArrayList<QuicConnection>()
                try {
                    repeat(WARM_UP) { connectEchoed(port).close() }
                    measure("quic-client-idle", GATE_CLIENT_HEAP, GATE_CLIENT_NATIVE, fdsPerConnection = 1.0, open = { count ->
                        repeat(count) {
                            held +=
                                connectEchoed(port)
                        }
                    })
                } finally {
                    held.forEach { runCatching { it.close() } }
                }
            }
        }

    /** The same with multipath agreed by both ends: what the option costs a connection that has no second path to open. */
    @Test
    fun quicClientIdleWithMultipath() =
        asAnApp {
            val identity = arrayOf(certPath("cert.crt"), certPath("cert.key"))
            Peer("com.ditchoom.quic.quiche.retained.QuicRetainedPeer", "serve", *identity, SEVERAL).use { peer ->
                val port =
                    peer
                        .line("READY port=")
                        .removePrefix("READY port=")
                        .trim()
                        .toInt()
                val held = ArrayList<QuicConnection>()
                try {
                    repeat(WARM_UP) { connectEchoed(port, options = retainedSeveralOptions).close() }
                    val name = "quic-client-idle-multipath"
                    measure(name, GATE_CLIENT_MP_HEAP, GATE_CLIENT_MP_NATIVE, fdsPerConnection = 1.0, open = { count ->
                        repeat(count) {
                            held +=
                                connectEchoed(port, options = retainedSeveralOptions)
                        }
                    })
                } finally {
                    held.forEach { runCatching { it.close() } }
                }
            }
        }

    /** The handshake alone: what a connection holds before any stream was opened, to tell the connection's state from a finished stream's. */
    @Test
    fun quicClientNoStream() =
        asAnApp {
            Peer("com.ditchoom.quic.quiche.retained.QuicRetainedPeer", "serve", certPath("cert.crt"), certPath("cert.key")).use { peer ->
                val port =
                    peer
                        .line("READY port=")
                        .removePrefix("READY port=")
                        .trim()
                        .toInt()
                val held = ArrayList<QuicConnection>()
                try {
                    repeat(WARM_UP) { connectEchoed(port).close() }
                    measure("quic-client-no-stream", GATE_CLIENT_NS_HEAP, GATE_CLIENT_NS_NATIVE, fdsPerConnection = 1.0, open = { count ->
                        repeat(count) {
                            held +=
                                connectEchoed(port, echoed = false)
                        }
                    })
                } finally {
                    held.forEach { runCatching { it.close() } }
                }
            }
        }

    /**
     * Streams finished on ONE connection: what each leaves behind, as the slope between [STREAMS_FEW] and [STREAMS_MANY]
     * streams. A finished stream whose buffers or table entries stay until the connection ends makes a connection that
     * serves many short streams grow without bound.
     */
    @Test
    fun quicManyFinishedStreamsOnOneConnection() =
        asAnApp {
            Peer("com.ditchoom.quic.quiche.retained.QuicRetainedPeer", "serve", certPath("cert.crt"), certPath("cert.key")).use { peer ->
                val port =
                    peer
                        .line("READY port=")
                        .removePrefix("READY port=")
                        .trim()
                        .toInt()
                val connection = connectEchoed(port, echoed = false)
                try {
                    repeat(WARM_UP * 10) { echoStream(connection) }
                    val base = RetainedMeter.settledLeast()
                    repeat(STREAMS_FEW) { echoStream(connection) }
                    val atFew = atRest()
                    repeat(STREAMS_MANY - STREAMS_FEW) { echoStream(connection) }
                    val atMany = atRest()
                    finishedStreams("quic-finished-streams-one-connection", base, atFew, atMany)
                } finally {
                    // swallowed-cause-ok: best-effort close in cleanup; what the test asserts has already been read
                    runCatching { connection.close() }
                }
            }
        }

    /** A reading once the connections have been idle for so long that they gave back what they keep for a next read. */
    private fun atRest(): RetainedMeter.Reading {
        Thread.sleep(IDLE_MS)
        return RetainedMeter.settledLeast()
    }

    /** What each finished stream left behind on its one connection: told, and held to the gates. */
    private fun finishedStreams(
        name: String,
        base: RetainedMeter.Reading,
        atFew: RetainedMeter.Reading,
        atMany: RetainedMeter.Reading,
    ) {
        val span = (STREAMS_MANY - STREAMS_FEW).toDouble()
        val heap = (atMany.heapBytes - atFew.heapBytes) / span
        val native = (atMany.nativeBytes - atFew.nativeBytes) / span
        println(
            "RETAINED $name: per finished stream, slope $STREAMS_FEW->$STREAMS_MANY: " +
                "heap %.1f B, native %.1f B (first $STREAMS_FEW from baseline: heap %.1f B)".format(
                    heap,
                    native,
                    (atFew.heapBytes - base.heapBytes) / STREAMS_FEW.toDouble(),
                ),
        )
        PerfEvidence.record(
            QuicRetainedMemoryTest::class.java,
            name,
            "heap bytes per finished stream",
            heap,
            "bytes",
            GATE_STREAM_HEAP.toDouble(),
        )
        PerfEvidence.record(
            QuicRetainedMemoryTest::class.java,
            name,
            "native bytes per finished stream",
            native,
            "bytes",
            GATE_STREAM_NATIVE.toDouble(),
        )
        assertTrue(heap <= GATE_STREAM_HEAP, "${"%.1f".format(heap)} heap bytes per finished stream, gate $GATE_STREAM_HEAP")
        assertTrue(
            native <= GATE_STREAM_NATIVE,
            "${"%.1f".format(native)} native bytes per finished stream, gate $GATE_STREAM_NATIVE",
        )
    }

    /**
     * The same on the side whose streams have a receiver: the peer opens each, sends a byte and its end; the receiver takes nothing of it, and
     * answers when it hears the end.
     */
    @Test
    fun quicManyFinishedStreamsOfAReceiver() =
        asAnApp {
            val scope = CoroutineScope(Dispatchers.Default)
            val tls = QuicTlsConfig.of(pemIdentity(pathOf(certPath("cert.crt")), pathOf(certPath("cert.key"))))
            val served = serveQuic(tls, retainedClientOptions.forServer(), BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val listener = (served as? QuicServe.Serving)?.value ?: fail("not serving: $served")
            val serving =
                scope.launch {
                    listener.serve {
                        bufferFactory.let { memory ->
                            acceptEachStream { answersAtTheEnd(this as QuicStream, memory) }
                        }
                    }
                }
            try {
                Peer("com.ditchoom.quic.quiche.retained.QuicRetainedPeer", listener.port.toString(), QuicRetainedPeer.STREAMS).use { peer ->
                    peer.line("READY")
                    var opened = 0

                    fun open(count: Int): RetainedMeter.Reading {
                        opened += count
                        peer.command("$count")
                        assertEquals("DONE $opened", peer.line("DONE"))
                        return atRest()
                    }
                    val base = open(WARM_UP * 10)
                    val atFew = open(STREAMS_FEW)
                    val atMany = open(STREAMS_MANY - STREAMS_FEW)
                    // A few of them kept are lost in the bytes: none may be there.
                    val kept = RetainedMeter.histogram()[StreamInbox::class.java.name]?.instances ?: 0L
                    assertEquals(0L, kept, "receivers of finished streams still held, of $STREAMS_MANY streams")
                    finishedStreams("quic-finished-streams-receiver", base, atFew, atMany)
                }
            } finally {
                serving.cancelAndJoin()
                listener.closeAll()
            }
        }

    /** The stream's handler: it is over once the receiver answered. */
    private suspend fun answersAtTheEnd(
        stream: QuicStream,
        memory: BufferFactory,
    ) {
        val answered = CompletableDeferred<Unit>()
        stream.receive.receive(
            object : QuicStreamReceiver {
                override fun onBytes(bytes: ReadBuffer) = Unit

                override fun onEnd(end: End) {
                    val one = memory.allocate(1.bytes)
                    one.writeByte(7)
                    one.resetForRead()
                    stream.send.seam.tryWriteValue(one)
                    one.freeIfNeeded()
                    stream.send.seam.tryWriteEnd()
                    answered.complete(Unit)
                }
            },
        )
        answered.await()
    }

    @Test
    fun quicServerNoStream() = serverCase("quic-server-no-stream", GATE_SERVER_NS_HEAP, GATE_SERVER_NS_NATIVE, "no-stream")

    @Test
    fun quicServerIdle() = serverCase("quic-server-idle", GATE_SERVER_HEAP, GATE_SERVER_NATIVE, "echo")

    @Test
    fun quicServerIdleWithMultipath() = serverCase("quic-server-idle-multipath", GATE_SERVER_MP_HEAP, GATE_SERVER_MP_NATIVE, SEVERAL)

    /** Connections that ended before anybody accepted them, each with one byte to read: what the line of those that wait keeps of one. */
    @Test
    fun quicServerEndedUnread() = serverCase("quic-server-ended-unread", GATE_SERVER_ENDED_HEAP, GATE_SERVER_ENDED_NATIVE, "ends-unread")

    private fun serverCase(
        name: String,
        gateHeap: Long,
        gateNative: Long,
        mode: String,
    ) = asAnApp {
        val scope = CoroutineScope(Dispatchers.Default)
        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(30.minutes) as IdleTimeout.After.Made.Ok).timeout)
                .forServer()
                .withAcceptQueue((AcceptQueueLength.of(WARM_UP + many) as AcceptQueueLength.Made.Ok).length)
                .let { if (mode == SEVERAL) it.withMultipath(QuicMultipath.OneSpare) else it }
        val tls = QuicTlsConfig.of(pemIdentity(pathOf(certPath("cert.crt")), pathOf(certPath("cert.key"))))
        val served = serveQuic(tls, options, BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
        val listener = (served as? QuicServe.Serving)?.value ?: fail("not serving: $served")
        val serving = scope.launch { if (mode != "ends-unread") listener.serve { echoConnection(this) } }
        try {
            Peer("com.ditchoom.quic.quiche.retained.QuicRetainedPeer", listener.port.toString(), mode).use { peer ->
                peer.line("READY")
                peer.command("$WARM_UP")
                peer.line("DONE")
                var dialed = WARM_UP
                measure(name, gateHeap, gateNative, fdsPerConnection = 0.0, open = { count ->
                    peer.command("$count")
                    dialed += count
                    assertEquals("DONE $dialed", peer.line("DONE"))
                })
            }
        } finally {
            serving.cancelAndJoin()
            listener.closeAll()
        }
    }

    private suspend fun measure(
        name: String,
        gateHeap: Long,
        gateNative: Long,
        fdsPerConnection: Double,
        open: suspend (Int) -> Unit,
    ) {
        val report = System.getProperty("retained.report")?.let { File(it).also(File::mkdirs) }
        val base = RetainedMeter.settledLeast()
        val baseHistogram = RetainedMeter.histogram()
        open(few)
        val atFew = atRest()
        val fewHistogram = RetainedMeter.histogram()
        open(many - few)
        val atMany = atRest()
        val manyHistogram = RetainedMeter.histogram()
        val span = (many - few).toDouble()
        val heap = (atMany.heapBytes - atFew.heapBytes) / span
        val live = (RetainedMeter.liveBytes(manyHistogram) - RetainedMeter.liveBytes(fewHistogram)) / span
        val native = (atMany.nativeBytes - atFew.nativeBytes) / span
        val rss = (atMany.rssKb - atFew.rssKb) * 1024 / span
        val descriptors = (atMany.descriptors - atFew.descriptors) / span
        val firstHeap = (atFew.heapBytes - base.heapBytes) / few.toDouble()
        val summary =
            "RETAINED $name: per idle connection, slope $few->$many: live %.1f B, heap %.0f B, native %.0f B, rss %.0f B, fds %.2f; " +
                "first $few from baseline: heap %.0f B (descriptors ${base.descriptors} -> ${atFew.descriptors} -> ${atMany.descriptors})" +
                "; idle in the buffer pool, the process's and not counted: ${atFew.poolIdleBytes / 1024} -> ${atMany.poolIdleBytes / 1024} KiB"
        println(summary.format(live, heap, native, rss, descriptors, firstHeap))
        if (report != null) {
            File(report, "$name.txt").writeText(
                summary.format(live, heap, native, rss, descriptors, firstHeap) +
                    "\n\nclass histogram, $few -> $many connections:\n" +
                    RetainedMeter.histogramDiff(fewHistogram, manyHistogram, many - few) +
                    "\n\nclass histogram, baseline -> $few connections:\n" +
                    RetainedMeter.histogramDiff(baseHistogram, fewHistogram, few) +
                    "\n\nNMT summary at $many:\n" +
                    RetainedMeter.nativeSummary(),
            )
        }
        PerfEvidence.record(QuicRetainedMemoryTest::class.java, name, "live bytes per idle connection", live, "bytes", gateHeap.toDouble())
        PerfEvidence.record(QuicRetainedMemoryTest::class.java, name, "heap bytes per idle connection", heap, "bytes")
        PerfEvidence.record(
            QuicRetainedMemoryTest::class.java,
            name,
            "native bytes per idle connection",
            native,
            "bytes",
            gateNative.toDouble(),
        )
        PerfEvidence.record(QuicRetainedMemoryTest::class.java, name, "rss bytes per idle connection", rss, "bytes")
        PerfEvidence.record(QuicRetainedMemoryTest::class.java, name, "descriptors per idle connection", descriptors, "fds")
        if (!gated) return
        assertTrue(
            kotlin.math.abs(descriptors - fdsPerConnection) < 0.01,
            "$name: $descriptors descriptors per connection, expected $fdsPerConnection (a connection that ended is no idle one)",
        )
        assertTrue(live <= gateHeap, "$name: ${"%.0f".format(live)} live bytes per idle connection, gate $gateHeap")
        assertTrue(native <= gateNative, "$name: ${"%.0f".format(native)} native bytes per idle connection, gate $gateNative")
    }

    private companion object {
        const val FEW = 1_000

        // Not fewer: the datagram engine's tables (a 15 KB long[] and a 2 KB PeerKey[] a connection) grow in steps, so a slope
        // taken at 4,000 reads 47 KB on both 97aa0e7f7 and its successor, against the 41 - 43 KB the gates hold at 10,000.
        const val MANY = 10_000
        const val WARM_UP = 20

        // From 10,000 on, when the code that opens and ends a stream is compiled, and over 15,000 streams: what a reading of the native memory
        // is off by (up to 0.5 MB) is then 33 B a stream at most, and was 132 and 144 B between 1,000 and 5,000.
        const val STREAMS_FEW = 10_000
        const val STREAMS_MANY = 25_000

        // A connection gives its idle read memory back five to ten seconds after its last read (IdleMemory): before that it is not idle, and what it
        // still held at the first count hid as much growth at the second (6 KB a connection was seen).
        const val IDLE_MS = 11_000L
        const val LINE_TIMEOUT_SECONDS = 300L

        // Gates, per idle connection. Heap: live bytes, the larger of what a Mac measured (JDK 25, 1,000 -> 10,000 connections, 2026-12-29;
        // two runs were within 20 B) and x64 Linux (up to 260 B more on the client rows, 30 on the server's, by CI's rows of the same day), plus 1 %.
        // Native: what the C allocator has out for the pool, quiche and BoringSSL ([MallocInUse]), the larger of two runs on a Mac (within 400 B)
        // plus 1 %, and one run on x64 Linux to 4,000 connections plus 2 %: macOS hands out 80 KiB for a slab of 64 under the JVM's own account. Before 2026-12-26 this row read the JDK's direct buffers, of which the pool makes none: always 0.
        // docs/perf-log.md has the values over time.
        // The resident set is reported, not gated: it moves
        // 170 - 230 KB a client connection between runs with the allocator's mood.
        private const val GATE_CLIENT_HEAP = 29_120L // measured 28,828 on Linux; 64 B of it are ServerProof, 24 B what the handshake says of moving
        private val GATE_CLIENT_NATIVE = onMacOrLinux(62_620L, 56_790L) // measured 61,996 and 55,667
        private const val GATE_SERVER_HEAP = 22_380L // measured 22,124
        private val GATE_SERVER_NATIVE = onMacOrLinux(42_900L, 38_710L) // measured 42,473 and 37,941
        private const val GATE_CLIENT_MP_HEAP = 29_790L // measured 29,491 on Linux, with the same 88 B
        private const val GATE_CLIENT_MP_NATIVE = 74_530L // measured 73,421 on macOS (option off 62,051)
        private const val GATE_SERVER_MP_HEAP = 23_330L // measured 23,069
        private const val GATE_SERVER_MP_NATIVE = 55_140L // measured 54,321 on macOS (option off 42,510)
        private const val GATE_SERVER_ENDED_HEAP = 15_770L // measured 15,581
        private const val GATE_SERVER_ENDED_NATIVE = 2_048L // measured 9 and 864, and 61
        private const val GATE_STREAM_HEAP = 128L // measured 6 - 9 B a finished stream on one connection (2026-12-12)
        private const val GATE_STREAM_NATIVE = 64L // measured 0.1 (2026-12-27)
        private const val GATE_CLIENT_NS_HEAP = 25_390L // measured 24,889 on Linux; 64 B of it are ServerProof
        private val GATE_CLIENT_NS_NATIVE = onMacOrLinux(60_430L, 54_760L) // measured 59,828 and 53,679
        private const val GATE_SERVER_NS_HEAP = 21_880L // measured 21,627
        private val GATE_SERVER_NS_NATIVE = onMacOrLinux(42_520L, 38_330L) // measured 42,096 and 37,572

        private fun onMacOrLinux(
            mac: Long,
            linux: Long,
        ): Long = if (System.getProperty("os.name") == "Mac OS X") mac else linux
    }
}
