package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.io.Arrival
import com.ditchoom.io.Deadline
import com.ditchoom.io.ReplaySafe
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.EarlyQuicConnection
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.fold
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.edge.serveByItsRule
import com.ditchoom.quic.read
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QuicConnectionCapture
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trace.RecordingWrites
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The `TESTCASE` names the server implements. Everything else answers [UNSUPPORTED]:
 *  - `retry`: quiche can send Retry, but this endpoint does not drive token validation yet.
 *  - `connectionmigration`: the runner's migration test is the server's preferred_address, which quiche
 *    does not advertise. The CLIENT is handed `transfer` there, so our client against a peer that
 *    advertises one is reported as a failure, which is accurate: it does not move to it.
 *  - `chacha20`, `ecn`, `v2`: quiche exposes no per-connection control for them.
 *  - `keyupdate`: served as `transfer` (the peer's client starts the updates and quiche follows them); as a
 *    client this endpoint answers [UNSUPPORTED]: quiche starts an update itself only after 2^22 packets of one key (the
 *    runner's transfer is a few thousand), and the endpoint's client has no handle on the connection to start one.
 *  - `http3`: http3 can serve it; wiring it in here is a follow-up.
 *
 * The client's tests and its `CLIENT_PARAMS` (`migrate=active`) are described at [runInteropClient]; the
 * server's `SERVER_PARAMS` (`streams=raised`) at [InteropStreamLimit].
 */
private val serverTests = setOf("handshake", "transfer", "multiconnect", "resumption", "zerortt", "keyupdate")

/**
 * This library as a [quic-interop-runner](https://github.com/quic-interop/quic-interop-runner) endpoint,
 * so its client and server are tested against other QUIC stacks (quic-go, ngtcp2, quinn, msquic, …)
 * and not only against quiche itself. Packaged by `quicInteropJar` into test-harness/quic-interop.
 *
 * The runner's contract, which run_endpoint.sh passes through as environment:
 *  - `ROLE` is `client` or `server`; `TESTCASE` names the test. A test this endpoint does not implement
 *    exits **127**, which the runner reports as "unsupported" rather than as a failure.
 *  - The protocol is `hq-interop` (HTTP/0.9 over QUIC): a request is `GET /<path>\r\n` on a fresh
 *    bidirectional stream, sent with FIN; the response is the file's bytes, sent with FIN.
 *  - The server serves `/www` with the certificate in `/certs`; the client downloads every URL in
 *    `REQUESTS` (space separated) into `/downloads/<path>`.
 *  - Key logs: `QUIC_KEYLOG_DIR` is set by run_endpoint.sh, which concatenates the per-connection files
 *    into the runner's `SSLKEYLOGFILE` so it can decrypt the capture.
 *  - run_endpoint.sh sets `JFR_FILE` and `TRACE_DIR` for every test but `transfer`, where a trace would
 *    hex-encode every datagram of a 10 MB download.
 *  - Java Flight Recorder: with `JFR_FILE` set, a ring of the last [JFR_RING_AGE] runs from the start,
 *    begun off the main thread so the first Initial is not delayed. The client writes it out only when it
 *    fails; the server when the runner stops it.
 *  - Replay traces: with `TRACE_DIR` set, every connection records its v1 trace (which also turns on the
 *    driver's flight recorder). The client keeps a connection's trace only when that connection failed;
 *    the server keeps every connection's, each up to [SERVER_TRACE_BUDGET] characters.
 */
fun main() {
    val role = System.getenv("ROLE")
    val test = System.getenv("TESTCASE").orEmpty()
    val recorder = FlightRecorderRing.fromEnvironment()
    val code =
        when (role) {
            "server" -> if (test in serverTests) runServer(test, recorder) else UNSUPPORTED
            "client" -> if (test == "keyupdate") UNSUPPORTED else runClient()
            else -> {
                System.err.println("ROLE must be client or server, was '$role'")
                1
            }
        }
    if (code != 0 && code != UNSUPPORTED) recorder.dump()
    System.out.flush()
    exitProcess(code)
}

/** The JVM's own flight recording of the endpoint, for a failure the QUIC traces do not explain. */
private sealed interface FlightRecorderRing {
    fun dump()

    data object Off : FlightRecorderRing {
        override fun dump() = Unit
    }

    class On(
        private val file: File,
    ) : FlightRecorderRing {
        private val recording =
            CompletableFuture.supplyAsync(
                {
                    jdk.jfr.Recording(jdk.jfr.Configuration.getConfiguration("default")).apply {
                        setMaxAge(java.time.Duration.ofMillis(JFR_RING_AGE.inWholeMilliseconds))
                        setToDisk(true)
                        start()
                    }
                },
                { task -> Thread(task, "jfr-ring-start").apply { isDaemon = true }.start() },
            )

        /**
         * Writes the ring to [file]. In the SIGTERM shutdown hook the JVM's own JFR hook may have stopped the recording
         * first ("No chunks"): that is said in one line, and the hook goes on, rather than an uncaught exception on it.
         */
        override fun dump() {
            try {
                recording.get().dump(file.toPath())
                System.err.println("flight recording written to $file")
            } catch (unwritten: java.io.IOException) {
                System.err.println("flight recording not written to $file: ${unwritten.cause?.cause?.message ?: unwritten.message}")
            }
        }
    }

    companion object {
        fun fromEnvironment(): FlightRecorderRing =
            when (val path = System.getenv("JFR_FILE").orEmpty()) {
                "" -> Off
                else -> On(File(path))
            }
    }
}

private val JFR_RING_AGE = 2.minutes

// ---- server -------------------------------------------------------------------------------------

private fun runServer(
    test: String,
    recorder: FlightRecorderRing,
): Int {
    val www = File(System.getenv("WWW") ?: "/www")
    val certs = File(System.getenv("CERTS") ?: "/certs")
    val port = System.getenv("PORT")?.toInt() ?: 443
    val streams = InteropStreamLimit.of(System.getenv("SERVER_PARAMS").orEmpty())
    val traces = TraceDirectory.fromEnvironment()
    val options =
        traces.serverOptions(
            interopBaseOptions(streams).forServer().withEarlyDataRule(
                if (test == "zerortt" ||
                    test == "resumption"
                ) {
                    EarlyDataRule.Accepted
                } else {
                    EarlyDataRule.Refused
                },
            ),
        )
    val tls = QuicTlsConfig.of(pemIdentity(pathOf(certs.resolve("cert.pem").path), pathOf(certs.resolve("priv.key").path)))
    warmUp(
        test,
        interopBaseOptions(streams).forServer().withEarlyDataRule(
            if (test == "zerortt" ||
                test == "resumption"
            ) {
                EarlyDataRule.Accepted
            } else {
                EarlyDataRule.Refused
            },
        ),
        tls,
        www,
    )
    return recordedBlocking(Dispatchers.IO) {
        val serving =
            async {
                val served =
                    serveByItsRule(
                        BindTo.at(IpAddress(DUAL_STACK), LocalPort.At(Port(port))),
                        tls,
                        options,
                        memory = leakedMemory(),
                    ) { listener ->
                        withContext(Dispatchers.IO) {
                            println("READY port=${listener.port.number} test=$test streams=$streams")
                            System.out.flush()
                        }
                        listener.serve {
                            val connection = this
                            serveInteropConnection(connection, www)
                        }
                    }
                when (served) {
                    is QuicServe.Serving -> 0
                    is QuicServe.NotServing -> 1.also { System.err.println("not serving: $served") }
                }
            }
        // The runner stops the server with SIGTERM. Ending the server, not just the process, lets every
        // connection free its quiche state, which is when quiche writes out the rest of its qlog.
        Runtime.getRuntime().addShutdownHook(
            Thread {
                recordedBlocking { withTimeoutOrNull(SHUTDOWN_BUDGET) { serving.cancelAndJoin() } }
                traces.flushServerTraces()
                recorder.dump()
            },
        )
        serving.await()
    }
}

/**
 * Runs the test's own client against a throwaway server of this process, before the real one binds, so the first
 * datagram of the real run meets loaded classes and compiled code: a cold JVM took 84-130 ms to create the first
 * connection, which inflated the peer's first RTT sample (31 ms on the wire) and, in `amplificationlimit`, pushed
 * a neqo that backs off from that sample past the 30 s idle timeout.
 *
 * The runner's simulator waits for the server's port before it starts the client (`server:443 is available`, up
 * to ten seconds), so time spent here delays the start of the test and drops no datagram; [WARMUP_BUDGET] is
 * well inside that wait. It cannot touch a test connection:
 *  - It is a second server with its own TLS context, so its session-ticket keys and address-validation tokens
 *    are random and its tickets decrypt nowhere else; the real server is created afterwards.
 *  - It binds an ephemeral loopback port, not the runner's, and serves a one-file directory of its own.
 *  - Its qlog, key log and trace files go to a directory that is deleted, by pointing the `quic.qlog.dir` and
 *    `quic.keylog.dir` properties there (they win over the environment) for the duration and clearing them.
 *  - A failure is only logged: the real server starts regardless.
 */
private fun warmUp(
    test: String,
    options: QuicServerOptions,
    tls: QuicTlsConfig,
    @Suppress("UNUSED_PARAMETER") www: File,
) {
    if (System.getenv("INTEROP_WARMUP") == "0") return
    val started = TimeSource.Monotonic.markNow()
    val scratch = Files.createTempDirectory("interop-warmup").toFile()
    val served = scratch.resolve("www").apply { mkdirs() }
    served.resolve("warm.txt").writeText("warm".repeat(256))
    val qlogProperty = System.getProperty("quic.qlog.dir")
    val keylogProperty = System.getProperty("quic.keylog.dir")
    val artifacts = scratch.resolve("artifacts").apply { mkdirs() }
    if (System.getenv("QUIC_QLOG_DIR").orEmpty().isNotEmpty()) System.setProperty("quic.qlog.dir", artifacts.path)
    if (System.getenv("QUIC_KEYLOG_DIR").orEmpty().isNotEmpty()) System.setProperty("quic.keylog.dir", artifacts.path)
    try {
        val traced = TraceDirectory.At(artifacts).serverOptions(options)
        val outcome =
            recordedBlocking(Dispatchers.IO) {
                withTimeoutOrNull(WARMUP_BUDGET) {
                    serveByItsRule(BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral), tls, traced, memory = leakedMemory()) { listener ->
                        val serving =
                            launch {
                                listener.serve {
                                    val connection = this
                                    serveInteropConnection(connection, served)
                                }
                            }
                        val warmTest = if (test in setOf("resumption", "zerortt")) test else "handshake"
                        val env =
                            mapOf(
                                "TESTCASE" to warmTest,
                                "REQUESTS" to
                                    "https://127.0.0.1:${listener.port.number}/warm.txt https://127.0.0.1:${listener.port.number}/warm.txt",
                                "DOWNLOADS" to scratch.resolve("downloads").path,
                            )
                        val code = runInteropClient(WarmupHost(env))
                        serving.cancelAndJoin()
                        code
                    }
                }
            }
        val code =
            when (outcome) {
                is QuicServe.Serving -> outcome.value
                is QuicServe.NotServing -> "not serving: $outcome"
                null -> "out of time"
            }
        println("WARMUP ${if (code == 0) "done" else "incomplete ($code)"} in ${started.elapsedNow()}")
    } catch (e: Exception) {
        System.err.println("warm-up failed, serving cold: $e")
    } finally {
        qlogProperty?.let { System.setProperty("quic.qlog.dir", it) } ?: System.clearProperty("quic.qlog.dir")
        keylogProperty?.let { System.setProperty("quic.keylog.dir", it) } ?: System.clearProperty("quic.keylog.dir")
        scratch.deleteRecursively()
    }
}

/** The shared client's host for [warmUp]: its own environment, downloads kept in memory-sized scratch files, no output. */
private class WarmupHost(
    private val env: Map<String, String>,
) : InteropHost {
    override fun env(name: String): String = env[name].orEmpty()

    override fun create(path: String): InteropDownload {
        val target = File(path)
        target.parentFile?.mkdirs()
        val out = FileOutputStream(target)
        return object : InteropDownload {
            override fun write(bytes: ByteArray) = out.write(bytes)

            override fun close() = out.close()
        }
    }

    override fun reportError(line: String) = System.err.println("warm-up client: $line")

    override fun flushOutput() = Unit
}

/** Well inside the simulator's ten-second wait for the server's port. */
private val WARMUP_BUDGET = 4.seconds

/** Inside the runner's ten-second stop timeout. */
private val SHUTDOWN_BUDGET = 5.seconds

/**
 * Every stream of [connection] the peer opens is a request, served by [serveRequest]; until the connection ends. When the
 * runner stops the server (SIGTERM cancels this), the library ends the connection gracefully with NO_ERROR itself.
 *
 * A handler runs on its loop's thread, which only waits in its poller: what it prints is queued ([InteropOutput]) and
 * written by a worker, in the order it was queued, and the file lookup and reads are a worker's too.
 */
internal suspend fun serveInteropConnection(
    connection: QuicConnection,
    www: File,
) {
    // hq-interop GETs are replay-safe: serving a file twice changes nothing, so a request that arrived as 0-RTT is answered
    // at once rather than after the handshake is confirmed.
    coroutineScope {
        val output = InteropOutput.writtenBy(this)
        try {
            // hq-interop sends nothing on a unidirectional stream; one is read to its end and dropped.
            launch {
                when (connection) {
                    is EarlyQuicConnection -> connection.acceptUniEachEarly { arrival -> replaySafe(arrival).seam.readEach { } }
                    else -> connection.acceptUniEach { stream -> stream.seam.readEach { } }
                }
            }
            when (connection) {
                is EarlyQuicConnection ->
                    connection.acceptEachEarly { arrival ->
                        serveRequest(connection, replaySafe(arrival), www, output)
                    }
                else -> connection.acceptEach { stream -> serveRequest(connection, stream, www, output) }
            }
        } finally {
            output.end()
        }
    }
}

/** The lines a connection's handlers print, written one at a time, in order, by a worker. */
private class InteropOutput private constructor(
    private val lines: Channel<Line>,
) {
    sealed interface Line {
        class Out(
            val text: String,
        ) : Line

        class Err(
            val text: String,
        ) : Line
    }

    /** Queues [line]; never waits. */
    fun out(line: String) {
        lines.trySend(Line.Out(line))
    }

    fun err(line: String) {
        lines.trySend(Line.Err(line))
    }

    /** No more lines: the worker writes what is queued and ends. */
    fun end() {
        lines.close()
    }

    companion object {
        fun writtenBy(scope: CoroutineScope): InteropOutput {
            val lines = Channel<Line>(Channel.UNLIMITED)
            scope.launch(Dispatchers.IO) {
                for (line in lines) {
                    when (line) {
                        is Line.Out -> println(line.text)
                        is Line.Err -> System.err.println(line.text)
                    }
                }
            }
            return InteropOutput(lines)
        }
    }
}

/** Where a request's path points: a file to send, or nothing a request may read. */
private sealed interface Served {
    class Found(
        val file: File,
        val length: Long,
    ) : Served

    data object Refused : Served
}

/** The file lookup is blocking (`canonicalFile` asks the file system): a worker's. */
private suspend fun lookUp(
    www: File,
    path: String,
): Served =
    withContext(Dispatchers.IO) {
        val file = www.resolve(path).canonicalFile
        if (!file.path.startsWith(www.canonicalPath) || !file.isFile) Served.Refused else Served.Found(file, file.length())
    }

/** Read `GET /path\r\n` to the request's FIN, then send the file and FIN. */
private suspend fun serveRequest(
    connection: QuicConnection,
    stream: QuicStream,
    www: File,
    output: InteropOutput,
) {
    val (send, receive) = stream
    val request = StringBuilder()
    while (!request.contains('\n')) {
        val read = receive.seam.read { bytes -> request.append(bytes.readText(bytes.remaining())) }
        if (read.fold({ false }, { true })) break
    }
    val path =
        request
            .lineSequence()
            .first()
            .trim()
            .removePrefix("GET")
            .trim()
            .trimStart('/')
    // Ties a request the peer reports giving up on, which it names by path, to the connection that served it.
    output.out("REQUEST session=${connection.identity.session.hex} path=/$path")
    val file =
        when (val served = lookUp(www, path)) {
            is Served.Found -> served
            Served.Refused -> {
                send.reset(QuicAppErrorCode(H3_REQUEST_REJECTED)) // hq-interop has no status line to send
                return
            }
        }
    when (val sent = sendFile(connection, send, file)) {
        StreamWrite.Written -> Unit
        is StreamWrite.NotWritten -> {
            output.err("request /$path failed: $sent")
            printConnectionState("FAILURE", connection, output::out)
        }
    }
}

/** H3_REQUEST_REJECTED's value. */
private const val H3_REQUEST_REJECTED = 0x10CL

/**
 * Send [served] and FIN the stream, the FIN riding the last chunk so a small file is one packet. A write waits as long
 * as the connection lives: its idle timeout, not a per-write bound, decides when the peer has gone.
 *
 * The file is read by one worker for the whole file, a chunk ahead of the writes through a small queue: the handler's thread
 * does not wait on the disk, and no hop is made per chunk.
 */
private suspend fun sendFile(
    connection: QuicConnection,
    send: QuicSendStream,
    served: Served.Found,
): StreamWrite {
    val buf = connection.bufferFactory.allocate(SEND_CHUNK.bytes)
    try {
        var left = served.length
        if (left == 0L) return send.seam.writeEnd()
        return coroutineScope {
            val chunks =
                produce(Dispatchers.IO, capacity = SEND_QUEUE) {
                    served.file.inputStream().use { input ->
                        var unread = served.length
                        while (unread > 0) {
                            val bytes = ByteArray(minOf(SEND_CHUNK.toLong(), unread).toInt())
                            val n = input.readNBytes(bytes, 0, bytes.size)
                            if (n < bytes.size) throw IOException("${served.file.path} ended $unread bytes early")
                            unread -= n
                            channel.send(bytes)
                        }
                    }
                }
            try {
                for (bytes in chunks) {
                    left -= bytes.size
                    buf.resetForWrite()
                    buf.writeBytes(bytes, 0, bytes.size)
                    buf.resetForRead()
                    val written =
                        if (left > 0) {
                            send.seam.write(buf, policy = Deadline.UntilClosed)
                        } else {
                            send.seam.write(buf, SendEnd.Finish, Deadline.UntilClosed)
                        }
                    if (written !is StreamWrite.Written) return@coroutineScope written
                }
                StreamWrite.Written
            } finally {
                chunks.cancel()
            }
        }
    } finally {
        buf.freeIfNeeded()
    }
}

private const val SEND_CHUNK = 64 * 1024
private const val SEND_QUEUE = 2

/** The dual-stack wildcard: the runner's `ipv6` test reaches the server over IPv6, every other over IPv4. */
private const val DUAL_STACK = "::"
private const val LOOPBACK = "127.0.0.1"

// ---- client -------------------------------------------------------------------------------------

/** The shared client ([runInteropClient]) on the JVM. */
private object JvmInteropHost : InteropHost {
    override fun env(name: String): String = System.getenv(name).orEmpty()

    override fun create(path: String): InteropDownload {
        val target = File(path)
        target.parentFile?.mkdirs()
        val out = FileOutputStream(target)
        return object : InteropDownload {
            override fun write(bytes: ByteArray) = out.write(bytes)

            override fun close() = out.close()
        }
    }

    override fun reportError(line: String) = System.err.println(line)

    override fun flushOutput() = System.out.flush()

    private val traces = TraceDirectory.fromEnvironment()

    override fun connectionCapture(): InteropConnectionCapture = traces.clientCapture()
}

/** Where replay traces go: `TRACE_DIR`, or nowhere. */
private sealed interface TraceDirectory {
    fun clientCapture(): InteropConnectionCapture

    fun serverOptions(base: QuicServerOptions): QuicServerOptions

    fun flushServerTraces()

    data object Unset : TraceDirectory {
        override fun clientCapture(): InteropConnectionCapture = InteropConnectionCapture.None

        override fun serverOptions(base: QuicServerOptions): QuicServerOptions = base.qlogWrittenThrough()

        override fun flushServerTraces() = Unit
    }

    class At(
        private val directory: File,
    ) : TraceDirectory {
        private val sequence = AtomicInteger()
        private val serverWriters = ConcurrentLinkedQueue<BudgetedTraceWriter>()

        override fun clientCapture(): InteropConnectionCapture = FileConnectionCapture(file("client"))

        override fun serverOptions(base: QuicServerOptions): QuicServerOptions =
            base.withReplay(
                QuicTraceCapture
                    .minting({
                        val writer = BudgetedTraceWriter(file("server").bufferedWriter(), SERVER_TRACE_BUDGET)
                        serverWriters.add(writer)
                        QuicConnectionCapture(writer.sink)
                    }, QlogDeclaration.NotBudgeted)
                    .withWrites(RecordingWrites.Through),
            )

        override fun flushServerTraces() = serverWriters.forEach(BudgetedTraceWriter::flush)

        private fun file(role: String): File = directory.resolve("$role-${sequence.incrementAndGet().toString().padStart(4, '0')}.trace")
    }

    companion object {
        fun fromEnvironment(): TraceDirectory =
            when (val dir = System.getenv("TRACE_DIR").orEmpty()) {
                "" -> Unset
                else -> At(File(dir).apply { mkdirs() })
            }
    }
}

/** A client connection's trace file, deleted when the connection succeeded. */
private class FileConnectionCapture(
    private val file: File,
) : InteropConnectionCapture {
    private val writer = BudgetedTraceWriter(file.bufferedWriter(), Long.MAX_VALUE)

    override fun options(base: QuicClientOptions): QuicClientOptions =
        base.withReplay(
            QuicTraceCapture
                .minting({
                    QuicConnectionCapture(writer.sink)
                }, QlogDeclaration.NotBudgeted)
                .withWrites(RecordingWrites.Through),
        )

    override fun keep() = writer.close()

    override fun discard() {
        writer.close()
        file.delete()
    }
}

/**
 * Trace lines to [out] until [budget] characters, then one `TRUNCATED` line. The sink is called one event
 * at a time (see [QuicTraceCapture.captureFor]), so the count needs no atomics.
 */
private class BudgetedTraceWriter(
    private val out: BufferedWriter,
    private val budget: Long,
) {
    private var written = 0L

    val sink =
        TraceSink { event ->
            if (written <= budget) {
                val line = event.toString()
                written += line.length
                out.write(if (written <= budget) line else "TRUNCATED after $budget characters")
                out.newLine()
                // The runner kills this process when a test is over: what is in the file is what there is.
                out.flush()
            }
        }

    fun flush() = out.flush()

    fun close() = out.close()
}

/** Large enough for every handshake test's whole connection, small enough that a 10 MB transfer stops early. */
private const val SERVER_TRACE_BUDGET = 16L * 1024 * 1024

private fun runClient(): Int {
    // Load quiche before the network is up, so the first Initial leaves as soon as it is: the runner's
    // rebinding tests move the client's port one second in, and a handshake that straddles the move cannot
    // be validated on the new path.
    loadQuicheApi()
    awaitNetwork(System.getenv("WAIT_FOR").orEmpty())
    return recordedBlocking(Dispatchers.IO) { runInteropClient(JvmInteropHost).also { freeClientConnections() } }
}

/** Polls `host:port` until it accepts a TCP connection: the simulator is up. Returns at once without one. */
private fun awaitNetwork(hostPort: String) {
    if (hostPort.isEmpty()) return
    val host = hostPort.substringBeforeLast(':')
    val port = hostPort.substringAfterLast(':').toInt()
    val deadline = TimeSource.Monotonic.markNow() + NETWORK_WAIT
    while (deadline.hasNotPassedNow()) {
        val reached =
            try {
                Socket().use { it.connect(InetSocketAddress(host, port), NETWORK_POLL.inWholeMilliseconds.toInt()) }
                true
            } catch (_: IOException) {
                false
            }
        if (reached) return
        Thread.sleep(NETWORK_POLL.inWholeMilliseconds)
    }
}

private val NETWORK_WAIT = 30.seconds
private val NETWORK_POLL = 10.milliseconds

private fun <S> replaySafe(arrival: Arrival<S>): S =
    when (arrival) {
        is Arrival.Confirmed -> arrival.stream
        is Arrival.Early -> arrival.acceptReplay(ReplaySafe.Idempotent)
    }
