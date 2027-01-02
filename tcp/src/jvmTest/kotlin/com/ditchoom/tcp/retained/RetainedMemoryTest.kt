@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp.retained

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.ViewCodec
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.TcpReceiving
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.connect
import com.ditchoom.tcp.receiveFrames
import com.ditchoom.tcp.testServerIdentity
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.evidence.PerfEvidence
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What the library RETAINS for a connection that has connected, echoed one byte and gone idle: the live heap and native
 * memory (read after a collection) as a slope between [FEW] and [MANY] idle connections, so what the process holds before
 * the first connection (loops, pools, class loading) is no part of it. The other end is a JVM of its own
 * ([RetainedPeer]), so only the measured side's connections are in this process. Run by `:tcp:retainedMemoryTest`, kept out
 * of `jvmTest`: it opens thousands of descriptors and settles the heap between counts.
 *
 * Every number is printed (and recorded as PerfEvidence); the gates are the measured value plus a stated margin, close over it. Measured values and their history are in docs/perf-log.md. `-Dretained.report=<dir>` adds, per case, the
 * class-histogram diff and the NMT summary; `-Dretained.few` / `-Dretained.many` change the counts (the gates then do not apply).
 */
class RetainedMemoryTest {
    private val few = Integer.getInteger("retained.few", FEW)
    private val many = Integer.getInteger("retained.many", MANY)
    private val gated = few == FEW && many == MANY

    private class Case(
        val name: String,
        val gateHeapPerConnection: Long,
        val gateNativePerConnection: Long,
    )

    private class Peer(
        vararg args: String,
    ) : AutoCloseable {
        val process: Process =
            ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").path,
                "-Xmx512m",
                "-cp",
                System.getProperty("java.class.path"),
                "com.ditchoom.tcp.retained.RetainedPeer",
                *args,
            ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        private val out = BufferedReader(InputStreamReader(process.inputStream))
        private val commands = process.outputStream.bufferedWriter()

        /** The peer's next line; a peer silent for [LINE_TIMEOUT_SECONDS] s fails the test (and dies with it). */
        fun line(): String =
            (
                java.util.concurrent.CompletableFuture
                    .supplyAsync { out.readLine() }
                    .get(LINE_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS) ?: fail("the peer ended")
            ).also { check(!it.startsWith("FAIL")) { "the peer failed: $it" } }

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

    /** Ten thousand connections leave ten thousand ephemeral ports in TIME_WAIT: the next case waits for them to drain. */
    @kotlin.test.BeforeTest
    fun portsAreFree() {
        System.getProperty("retained.classpathFile")?.let { File(it).writeText(System.getProperty("java.class.path")) }
        repeat(40) {
            val waiting =
                try {
                    val process = ProcessBuilder("netstat", "-an").redirectErrorStream(true).start()
                    process.inputStream.bufferedReader().useLines { lines -> lines.count { "TIME_WAIT" in it } }
                } catch (_: Exception) {
                    0
                }
            if (waiting < 1_500) return
            Thread.sleep(3_000)
        }
    }

    // ---- the cases -------------------------------------------------------------------------------------------------

    @Test
    fun tcpClientIdle() = clientCase(Case("tcp-client-idle", GATE_TCP_CLIENT_HEAP, GATE_PLAIN_NATIVE), tls = false, parkedRead = false)

    @Test
    fun tcpClientParkedRead() =
        clientCase(Case("tcp-client-parked-read", GATE_TCP_CLIENT_PARKED_HEAP, GATE_PLAIN_NATIVE), tls = false, parkedRead = true)

    @Test
    fun tlsClientIdle() = clientCase(Case("tls-client-idle", GATE_TLS_CLIENT_HEAP, GATE_TLS_IDLE_NATIVE), tls = true, parkedRead = false)

    @Test
    fun tlsClientParkedRead() =
        clientCase(Case("tls-client-parked-read", GATE_TLS_CLIENT_PARKED_HEAP, GATE_TLS_PARKED_NATIVE), tls = true, parkedRead = true)

    @Test
    fun tcpServerAcceptedParkedRead() =
        serverCase(Case("tcp-server-parked-read", GATE_TCP_SERVER_HEAP, GATE_PLAIN_NATIVE), parkedRead = true)

    @Test
    fun tcpServerAcceptedNoRead() =
        serverCase(Case("tcp-server-no-read", GATE_TCP_SERVER_NO_READ_HEAP, GATE_PLAIN_NATIVE), parkedRead = false)

    /** A receiver on the connection's own thread that has answered one frame: what the feed holds between frames, its reply buffer with it. */
    @Test
    fun tcpServerReceivingFrames() =
        serverCase(Case("tcp-server-receiving", GATE_TCP_SERVER_RECEIVING_HEAP, GATE_RECEIVING_NATIVE)) {
            val receiving = receiveFrames(OneByteFrames) { _, reply -> reply.send(1.bytes) { it.writeByte(1) } }
            check(receiving == TcpReceiving.Receiving) { "not receiving: $receiving" }
            kotlinx.coroutines.awaitCancellation()
        }

    @Test
    fun tlsServerAcceptedNoRead() =
        serverCase(Case("tls-server-no-read", GATE_TLS_SERVER_NO_READ_HEAP, GATE_TLS_IDLE_NATIVE), parkedRead = false, tls = true)

    @Test
    fun tlsServerAcceptedParkedRead() =
        serverCase(Case("tls-server-parked-read", GATE_TLS_SERVER_PARKED_HEAP, GATE_TLS_PARKED_NATIVE), parkedRead = true, tls = true)

    @Test
    fun sessionClientIdle() = sessionCase(Case("session-client-idle", GATE_SESSION_HEAP, GATE_SESSION_NATIVE), tls = false)

    @Test
    fun sessionTlsClientIdle() = sessionCase(Case("session-tls-client-idle", GATE_SESSION_TLS_HEAP, GATE_SESSION_NATIVE), tls = true)

    // ---- the measurement -------------------------------------------------------------------------------------------

    private fun clientCase(
        case: Case,
        tls: Boolean,
        parkedRead: Boolean,
    ) = runBlocking {
        Peer("serve", if (tls) "tls" else "plain").use { peer ->
            val port = peer.line().removePrefix("PORT ").toInt()
            val config = TransportConfig.Default.leaked()
            val clientTls: ClientTls = if (tls) TlsConfig.Insecure else ClientTls.Plaintext
            val scope = CoroutineScope(Dispatchers.Default)
            val held = ArrayList<TcpConnection>()
            val reads = ArrayList<Job>()

            suspend fun open(count: Int) {
                repeat(count) {
                    val socket =
                        TcpConnection
                            .connect(
                                Dial("127.0.0.1", port),
                                clientTls,
                                config = config,
                            ).orReturn { fail("no connection: $it") }
                    socket.write { writeText("x") }.orThrow()
                    assertEquals("x", socket.readString(deadline = 30.seconds))
                    held += socket
                    if (parkedRead) reads += scope.launch { runCatching { socket.readString(deadline = 30.minutes) } }
                }
            }
            try {
                // The first connections pay for loops, pools and class loading; they are closed before the baseline.
                val warm = ArrayList<TcpConnection>()
                repeat(WARM_UP) {
                    val socket =
                        TcpConnection
                            .connect(
                                Dial("127.0.0.1", port),
                                clientTls,
                                config = config,
                            ).orReturn { fail("no connection: $it") }
                    socket.write { writeText("x") }.orThrow()
                    socket.readString(deadline = 30.seconds)
                    warm += socket
                }
                // Aborted, not closed: a reset leaves no TIME_WAIT behind, and ten thousand of those exhaust the machine's ephemeral ports.
                warm.forEach { it.abort() }
                measure(case, peer.pid, open = { open(it) })
            } finally {
                reads.forEach { it.cancelAndJoin() }
                held.forEach { runCatching { it.abort() } }
            }
        }
    }

    /**
     * A sans-io session over the pump ([com.ditchoom.io.drive]), as every protocol on this library runs: dialled, nothing sent, nothing read.
     * What a WebSocket, an MQTT or an HTTP/2 connection holds at rest is this plus its own machine's state.
     */
    private fun sessionCase(
        case: Case,
        tls: Boolean,
    ) = runBlocking {
        Peer("serve", if (tls) "tls" else "plain").use { peer ->
            val port = peer.line().removePrefix("PORT ").toInt()
            val config = TransportConfig.Default.leaked()
            val clientTls: ClientTls = if (tls) TlsConfig.Insecure else ClientTls.Plaintext
            val scope = CoroutineScope(Dispatchers.Default)
            val running = ArrayList<Job>()
            val machines = IdleMachines()
            var dialled = 0

            /**
             * Dials [count] sessions, [DIAL_BATCH] at a time. A batch is over when the peer has accepted it and every session of it is live, so
             * the peer's accept queue never holds more than one batch, however slowly it accepts: macOS resets the clients past the queue.
             */
            suspend fun open(count: Int) {
                var left = count
                while (left > 0) {
                    val batch = minOf(left, DIAL_BATCH)
                    repeat(batch) {
                        running +=
                            scope.launch {
                                val session = Session(machines, Limits.Default, Reconnect.Never)
                                val ended = session.runOn(TcpConnection.transport(Dial("127.0.0.1", port), clientTls, config = config))
                                machines.came.send(Came.Ended(ended.toString()))
                            }
                    }
                    repeat(batch) {
                        when (val came = withTimeout(LINE_TIMEOUT_SECONDS.seconds) { machines.came.receive() }) {
                            Came.Live -> Unit
                            is Came.Ended -> fail("a session ended while the case ran: ${came.how}")
                        }
                    }
                    dialled += batch
                    peer.command("$dialled")
                    assertEquals("ACCEPTED $dialled", peer.line())
                    left -= batch
                }
            }
            try {
                open(WARM_UP)
                running.forEach { it.cancelAndJoin() }
                running.clear()
                // The warm-up's own ends, which were asked for.
                while (machines.came.tryReceive().isSuccess) Unit
                measure(case, peer.pid, open = { count ->
                    open(count)
                })
            } finally {
                running.forEach { it.cancelAndJoin() }
            }
        }
    }

    private fun serverCase(
        case: Case,
        parkedRead: Boolean,
        tls: Boolean = false,
    ) = serverCase(case, tls) {
        readString(deadline = 30.seconds).let { text -> write { writeText(text) } }.orThrow()
        if (parkedRead) runCatching { readString(deadline = 30.minutes) } else kotlinx.coroutines.awaitCancellation()
    }

    /**
     * Each connection the peer opens is [serves]'s: it answers the peer's byte with one, and holds the connection. It is the listener's own
     * handler: one around it is an object of this test's for every connection, which the gates would count.
     */
    private fun serverCase(
        case: Case,
        tls: Boolean = false,
        serves: suspend TcpConnection.() -> Unit,
    ) = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        val config = TransportConfig.Default.leaked()
        val serverTls: ServerTls = if (tls) TlsServerConfig.of(testServerIdentity()) else ServerTls.Plaintext
        val server =
            TcpListener
                .bind(
                    BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                    serverTls,
                    config = config,
                    backlog = (Backlog.AtMost.of(4096) as Backlog.AtMost.Made.Ok).backlog,
                ).orReturn {
                    fail("not bound: $it")
                }
        val serving =
            scope.launch {
                server.serve(handler = serves)
            }
        Peer(*(listOf("dial", server.port.toString()) + if (tls) listOf("tls") else emptyList()).toTypedArray()).use { peer ->
            check(peer.line() == "READY")
            try {
                peer.command("$WARM_UP")
                check(peer.line() == "DONE $WARM_UP")
                var dialed = WARM_UP
                measure(case, peer.pid, open = { count ->
                    peer.command("$count")
                    dialed += count
                    assertEquals("DONE $dialed", peer.line())
                })
            } finally {
                peer.close()
                serving.cancelAndJoin()
                server.stopAccepting()
            }
        }
    }

    /** Opens [few] then [many] idle connections through [open], reads the process after each, and checks the slope against [case]'s gates. */
    private suspend fun measure(
        case: Case,
        peerPid: Long,
        open: suspend (Int) -> Unit,
    ) {
        val report = System.getProperty("retained.report")?.let { File(it).also(File::mkdirs) }
        // The warm-up's own connections are closing; give the loops and the kernel the time.
        val base = RetainedMeter.settledLeast()
        val baseHistogram = RetainedMeter.histogram()
        open(few)
        Thread.sleep(IDLE_MS)
        val atFew = RetainedMeter.settledLeast()
        val fewHistogram = RetainedMeter.histogram()
        open(many - few)
        Thread.sleep(IDLE_MS)
        val atMany = RetainedMeter.settledLeast()
        val manyHistogram = RetainedMeter.histogram()

        val span = (many - few).toDouble()
        val heap = (atMany.heapBytes - atFew.heapBytes) / span
        val live = (RetainedMeter.liveBytes(manyHistogram) - RetainedMeter.liveBytes(fewHistogram)) / span
        val native = (atMany.nativeBytes - atFew.nativeBytes) / span
        val rss = (atMany.rssKb - atFew.rssKb) * 1024 / span
        val nativeCommitted =
            if (atMany.nativeCommittedKb >=
                0
            ) {
                (atMany.nativeCommittedKb - atFew.nativeCommittedKb) * 1024 / span
            } else {
                Double.NaN
            }
        val descriptors = (atMany.descriptors - atFew.descriptors) / span
        val kernelTcp = if (atMany.kernelSlabKb >= 0) (atMany.kernelSlabKb - atFew.kernelSlabKb) * 1024 / span else Double.NaN
        val firstHeap = (atFew.heapBytes - base.heapBytes) / few.toDouble()
        val summary =
            "RETAINED ${case.name}: per idle connection, slope $few->$many: live %.1f B, heap %.0f B, native %.0f B, native(NMT) %.0f B, " +
                "rss %.0f B, fds %.2f, kernel Slab(both ends, host-wide) %.0f B; first $few from baseline: heap %.0f B " +
                "(descriptors ${base.descriptors} -> ${atFew.descriptors} -> ${atMany.descriptors}); " +
                "idle in the buffer pool, the process's and not counted: ${atFew.poolIdleBytes / 1024} -> ${atMany.poolIdleBytes / 1024} KiB"
        println(summary.format(live, heap, native, nativeCommitted, rss, descriptors, kernelTcp, firstHeap))
        if (report != null) {
            File(report, "${case.name}.txt").writeText(
                summary.format(live, heap, native, nativeCommitted, rss, descriptors, kernelTcp, firstHeap) +
                    "\n\nclass histogram, $few -> $many connections:\n" +
                    RetainedMeter.histogramDiff(fewHistogram, manyHistogram, many - few) +
                    "\n\nclass histogram, baseline -> $few connections:\n" +
                    RetainedMeter.histogramDiff(baseHistogram, fewHistogram, few) +
                    "\n\nNMT summary at $many:\n" +
                    RetainedMeter.nativeSummary(),
            )
        }
        PerfEvidence.record(
            RetainedMemoryTest::class.java,
            case.name,
            "live bytes per idle connection",
            live,
            "bytes",
            case.gateHeapPerConnection.toDouble(),
        )
        PerfEvidence.record(RetainedMemoryTest::class.java, case.name, "heap bytes per idle connection", heap, "bytes")
        PerfEvidence.record(
            RetainedMemoryTest::class.java,
            case.name,
            "native bytes per idle connection",
            native,
            "bytes",
            case.gateNativePerConnection.toDouble(),
        )
        PerfEvidence.record(RetainedMemoryTest::class.java, case.name, "rss bytes per idle connection", rss, "bytes")
        PerfEvidence.record(RetainedMemoryTest::class.java, case.name, "descriptors per idle connection", descriptors, "fds")

        if (!gated) return
        assertTrue(descriptors in 0.99..1.01, "${case.name}: a connection holds $descriptors descriptors, not one")
        assertTrue(
            live <= case.gateHeapPerConnection,
            "${case.name}: ${"%.0f".format(live)} live bytes per idle connection, gate ${case.gateHeapPerConnection}. What grew: " +
                "-Pretained.report=<dir> here and on the last release, and compare the class histograms of the two",
        )
        assertTrue(
            native <= case.gateNativePerConnection,
            "${case.name}: ${"%.0f".format(native)} native bytes per idle connection, gate ${case.gateNativePerConnection}",
        )
    }

    /** Frames of one byte, as a view; one for all connections, so that none holds a codec of its own. */
    private object OneByteFrames : Codec<Unit>, ViewCodec<Unit>, FrameDetector {
        override val wireSize: WireSize get() = WireSize.exact(1.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Unit,
            context: EncodeContext,
        ) {
            buffer.writeByte(1)
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ) = buffer.position(buffer.position() + 1)

        override fun frameSize(
            stream: StreamProcessor,
            baseOffset: Int,
        ): FrameSize = FrameSize.declared(0, 1L)
    }

    private sealed interface Came {
        /** Its link is up, TLS included. */
        data object Live : Came

        class Ended(
            val how: String,
        ) : Came
    }

    /**
     * The machine of the session cases: it keeps nothing and says nothing, so what is measured is the connection and the pump under it. (The
     * test kit's `Frames` machine holds three channels, about 2 KB of its own, which is a protocol's cost and not the library's.)
     */
    private class IdleMachines : MachineFactory {
        /** What became of the sessions, in order: each is live once, and ends once. */
        val came = Channel<Came>(Channel.UNLIMITED)

        private val machine =
            object : Machine {
                override fun onBytes(
                    input: Inlet,
                    mark: Mark,
                    now: Nanos,
                ): Want {
                    input.bytes.let { it.position(it.limit()) }
                    return Want.More
                }

                override fun onFlush(
                    out: Outlet,
                    now: Nanos,
                ): Next = Next.Idle

                override fun onEnd(
                    end: com.ditchoom.outcome.Failure,
                    now: Nanos,
                ) = Unit
            }

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = machine.also { check(came.trySend(Came.Live).isSuccess) }

        override fun verdict(end: com.ditchoom.outcome.Failure): com.ditchoom.outcome.Failure = end
    }

    companion object {
        /** Runs the named cases outside Gradle (`java -cp <the test classpath> ...RetainedMemoryTest tcpClientIdle ...`), for a host Gradle is not on. */
        @JvmStatic
        fun main(names: Array<String>) {
            for (name in names) {
                val test = RetainedMemoryTest()
                test.portsAreFree()
                RetainedMemoryTest::class.java.getMethod(name).invoke(test)
            }
            System.out.flush()
            Runtime.getRuntime().halt(0)
        }

        private const val FEW = 1_000
        private const val MANY = 4_000
        private const val WARM_UP = 40

        // A connection gives its idle read memory back five to ten seconds after its last read (IdleMemory): before that it is not idle, and what it
        // still held at the first count hid as much growth at the second (6 KB a connection was seen).
        private const val IDLE_MS = 11_000L
        private const val LINE_TIMEOUT_SECONDS = 180L
        private const val DIAL_BATCH = 50

        // Gates, in live bytes per idle connection, 1,000 -> 4,000 connections: the larger value of two runs (one on a Mac, one on x64
        // Linux, JDK 25, 2026-12-28) plus 60 B, rounded up to ten. A run repeats another on the same machine to 10 B on most rows and to
        // 50 B on two, and Linux is no more than 10 B over the Mac, so the gate lets through one or two small objects a connection and no
        // more. It had 13 % of room until then, and 960 B went in under it in two days (docs/perf-log.md, "What an idle connection keeps").
        // A red one is a question: what does the connection hold now, for what, and must it hold it while nothing happens? Raise it only
        // with that answer, in the perf log.
        // The five TLS rows rose 37 to 40 B on 2026-12-25 (the plain rows 8 B): TlsRecords keeps the one bound of a write (asked, began) and of a
        // read (began, its state, the passes made late) in fields, as five fields cost 40 B; they are state of the bound, needed by every write and
        // read, and held in fields so that an operation allocates nothing.
        // The five server rows rose 75 to 82 B on 2026-12-31: one handler runner serves TCP, HTTP/2 and HTTP/3 (HandlerRunner), and a connection
        // keeps its seat and the runner's lambdas while its handler waits. Which objects exactly is not measured yet; docs/perf-log.md has it as open.
        private const val GATE_TCP_CLIENT_HEAP = 3_890L // measured 3,827
        private const val GATE_TCP_CLIENT_PARKED_HEAP = 4_600L // measured 4,533
        private const val GATE_TCP_SERVER_HEAP = 5_270L // measured 5,204
        private const val GATE_TCP_SERVER_NO_READ_HEAP = 4_700L // measured 4,629
        private const val GATE_TCP_SERVER_RECEIVING_HEAP = 6_270L // measured 6,204: the bare connection plus the feed
        private const val GATE_RECEIVING_NATIVE = 6_144L // measured 5,154: the reply buffer, kept for the next frame
        private const val GATE_TLS_CLIENT_HEAP = 9_230L // measured 9,164
        private const val GATE_TLS_CLIENT_PARKED_HEAP = 10_080L // measured 10,015
        private const val GATE_TLS_SERVER_NO_READ_HEAP = 10_500L // measured 10,436
        private const val GATE_TLS_SERVER_PARKED_HEAP = 11_050L // measured 10,985

        // The bare connection plus the pump and the session, whose write under way knows whose turn it is with its memory.
        private const val GATE_SESSION_HEAP = 9_380L // measured 9,313
        private const val GATE_SESSION_TLS_HEAP = 15_960L // measured 15,892
        private const val GATE_SESSION_NATIVE = 1_024L // measured -3 and -48: a waiting read and an idle write hold no buffer
        private const val GATE_PLAIN_NATIVE = 1_024L // measured -57 to 108: a plain connection holds no read buffer
        private const val GATE_TLS_IDLE_NATIVE = 1_024L // measured -174 and -6
        private const val GATE_TLS_PARKED_NATIVE = 1_024L // measured 101: a waiting read takes no chunk
    }
}
