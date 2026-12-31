@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.fold
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.core.edge.OnSetupLane
import com.ditchoom.quic.quiche.core.edge.closeAndJoin
import com.ditchoom.quic.read
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trace.RecordingWrites
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.transport.HostResolver
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicLong
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The client half of the [quic-interop-runner](https://github.com/quic-interop/quic-interop-runner)
 * endpoint, shared by the JVM endpoint (`QuicInteropEndpoint`) and the Kotlin/Native one
 * (`NativeQuicInteropClient`), so the runner's matrix and the native lanes drive the same client. It connects
 * with `connectQuic` on the core ([connectQuicOnCore]) and opens one stream per request in its block form.
 *
 * The contract, read through [InteropHost.env]: `TESTCASE` names the test, `REQUESTS` the URLs
 * (space separated), `DOWNLOADS` the directory each response is written to, and `CLIENT_PARAMS` with
 * `migrate=active` turns `transfer` into the migrating transfer ([downloadAllMigrating]). The protocol is
 * `hq-interop`: a request is `GET /<path>\r\n` on a fresh bidirectional stream, sent with FIN; the response is
 * the file.
 */
internal val HQ = ApplicationProtocol("hq-interop")

/** The exit code the runner reads as "this endpoint does not implement the test". */
internal const val UNSUPPORTED = 127

/**
 * How long a connect may take, the outer bound; [INTEROP_HANDSHAKE_BOUND] is the one that ends a stuck handshake.
 */
internal val CONNECT_TIMEOUT = 5.minutes

/**
 * How long one client connection's handshake may take. `handshakeloss` and `handshakecorruption` run 50 connections
 * in 300 s (quic-interop-runner's TestCaseHandshakeLoss), and a handshake under 30% loss completes in seconds. A peer
 * that acknowledges every probe and never re-sends its lost ServerHello (kwik) keeps the idle timer alive, so without
 * this bound one handshake ran 265 s, until the runner killed the test. Not retried: the runner counts one handshake
 * per server source connection ID and wants exactly 50, so a retried connection fails the count either way.
 */
internal val INTEROP_HANDSHAKE_BOUND = 60.seconds

/**
 * The `TESTCASE` names the client implements, as the runner hands them to the endpoint: `longrtt`
 * arrives as `handshake`; `multiplexing`, the loss, corruption, blackhole, rebind, ipv6 and goodput tests
 * as `transfer`; `handshakeloss`/`handshakecorruption` as `multiconnect`. quiche follows a Retry on its own.
 */
internal val clientTests = setOf("handshake", "transfer", "multiconnect", "retry", "resumption", "zerortt")

/** What the client needs from the platform it runs on. */
internal interface InteropHost {
    /** The environment variable [name], or empty when it is not set. */
    fun env(name: String): String

    /** A new file at [path], its parent directories made. */
    fun create(path: String): InteropDownload

    /** One line of diagnostics on standard error. */
    fun reportError(line: String)

    fun flushOutput()

    /** A fresh replay trace for the next connection. */
    fun connectionCapture(): InteropConnectionCapture = InteropConnectionCapture.None
}

/**
 * One connection's deterministic-replay trace (`QuicClientOptions.trace`), which also turns on the connection's
 * flight recorder: [keep] when the connection failed, [discard] when it did what it was asked.
 */
internal interface InteropConnectionCapture {
    fun options(base: QuicClientOptions): QuicClientOptions

    fun keep()

    fun discard()

    /** No trace: the platform has nowhere to keep one. */
    object None : InteropConnectionCapture {
        override fun options(base: QuicClientOptions): QuicClientOptions = base.qlogWrittenThrough()

        override fun keep() = Unit

        override fun discard() = Unit
    }
}

/**
 * These options for an endpoint whose process is killed when its test is over: a qlog the environment asks for is in its file before the
 * connection goes on. The capture that says so hears of every event and keeps none.
 */
internal fun QuicClientOptions.qlogWrittenThrough(): QuicClientOptions =
    when (environmentSetting("quic.qlog.dir", "QUIC_QLOG_DIR")) {
        EnvironmentSetting.Unset -> this
        is EnvironmentSetting.Value -> withReplay(hearsAndKeepsNothing())
    }

/** The same, for a server. */
internal fun QuicServerOptions.qlogWrittenThrough(): QuicServerOptions =
    when (environmentSetting("quic.qlog.dir", "QUIC_QLOG_DIR")) {
        EnvironmentSetting.Unset -> this
        is EnvironmentSetting.Value -> withReplay(hearsAndKeepsNothing())
    }

private fun hearsAndKeepsNothing(): QuicTraceCapture = QuicTraceCapture.sharing { }.withWrites(RecordingWrites.Through)

/** A response body being written to disk. */
internal interface InteropDownload {
    fun write(bytes: ByteArray)

    fun close()
}

/** An `https://host[:port]/path` request URL. */
internal class InteropUrl(
    val host: String,
    val port: Int,
    val path: String,
) {
    companion object {
        fun parse(url: String): InteropUrl {
            val rest = url.substringAfter("://")
            val authority = rest.substringBefore('/')
            val path = "/" + rest.substringAfter('/', "")
            val (host, port) =
                if (authority.startsWith('[')) {
                    authority.substring(1, authority.indexOf(']')) to authority.substringAfter("]:", "")
                } else {
                    authority.substringBefore(':') to authority.substringAfter(':', "")
                }
            return InteropUrl(host, port.toIntOrNull() ?: 443, path)
        }
    }
}

internal fun interopBaseOptions(streams: InteropStreamLimit = InteropStreamLimit.Standard) =
    QuicClientOptions.Default
        .withApplicationProtocols(listOf(HQ))
        .withCertificateCheck(QuicCertificateCheck.Skipped)
        .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
        // The runner's loss and corruption tests stretch a handshake over many PTOs: only the idle timeout ends one on the
        // server, as the runner's own endpoints do; the client bounds its own ([interopClientOptions]).
        .withHandshakePolicy(HandshakePolicy.UntilClosed)
        // The interop transfers are up to 10 MB per file and thousands of streams per connection; the
        // stream limit is raised as streams finish (`multiplexing` requires the initial one to be at most
        // 1000). A client that writes each request in one stream_send and ignores a partial write (quiche's
        // http09 client) truncates every request that does not fit in its congestion window, so the limit
        // is kept to a burst of requests that does.
        .withFlowControl(
            FlowControl.Default
                .withInitialMaxData((64L * 1024 * 1024).bytes)
                .withInitialMaxStreamDataBidiLocal((16L * 1024 * 1024).bytes)
                .withInitialMaxStreamDataBidiRemote((16L * 1024 * 1024).bytes),
        ).withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(streams.initialMaxStreamsBidi.toUInt())))
        // Every connection makes its own handshake: a ticket another test's connection left behind would turn a
        // `handshake` or `multiconnect` into a resumption. `resumption` and `zerortt` hand their ticket over themselves.
        .withSessionStore(QuicSessionStore.NotKept)

/** What every client connection runs with: the server's options, a bounded handshake and no migration. */
internal fun interopClientOptions(): QuicClientOptions =
    interopBaseOptions()
        .withMigration(ClientMigration.Never)
        .withHandshakePolicy(HandshakePolicy.Bounded(INTEROP_HANDSHAKE_BOUND))

/** The bidirectional stream limit this endpoint advertises; the server's comes from `SERVER_PARAMS`. */
internal enum class InteropStreamLimit(
    val initialMaxStreamsBidi: Long,
) {
    /** About 100 requests of under 50 bytes each: a burst that fits a client's initial congestion window. */
    Standard(100),

    /**
     * `streams=raised`: the limit xquic's client assumes before it has the server's transport parameters, so
     * `multiplexing` against it is proven at a limit it does not exceed while [Standard] proves enforcement.
     */
    Raised(128),
    ;

    companion object {
        fun of(params: String): InteropStreamLimit = if (params.split(' ').contains("streams=raised")) Raised else Standard
    }
}

/** What the client does beyond what `TESTCASE` asks, from `CLIENT_PARAMS`. */
private enum class ClientMode {
    Plain,

    /** `migrate=active`: `transfer` while the connection moves ([downloadAllMigrating]). */
    ActiveMigration,
}

/** Runs the client for `TESTCASE` and answers the endpoint's exit code. */
internal suspend fun runInteropClient(host: InteropHost): Int {
    val test = host.env("TESTCASE")
    if (test !in clientTests) return UNSUPPORTED
    val urls =
        host
            .env("REQUESTS")
            .split(' ')
            .filter { it.isNotBlank() }
            .map(InteropUrl::parse)
    if (urls.isEmpty()) {
        host.reportError("REQUESTS is empty")
        return 1
    }
    val downloads = Downloads(host, host.env("DOWNLOADS").ifEmpty { "/downloads" })
    val mode = if (host.env("CLIENT_PARAMS").split(' ').contains("migrate=active")) ClientMode.ActiveMigration else ClientMode.Plain
    // INTEROP_FLOW=default: the library's own flow-control defaults, as a plain `connect` gives them (netem-bulk-grid.py).
    val options =
        interopClientOptions()
            .let { if (host.env("INTEROP_FLOW") == "default") it.withFlowControl(FlowControl.Default) else it }
            // INTEROP_UDP_PAYLOAD=<bytes>: the advertised max_udp_payload_size, which sets the datagram size a peer sends us.
            .let { o -> host.env("INTEROP_UDP_PAYLOAD").toLongOrNull()?.let { o.withMaxUdpPayloadSize(it.bytes) } ?: o }
    return try {
        val peer = singleCandidate(urls.first())
        when (test) {
            // Two connections: the first fetches one file and keeps the ticket, the second resumes.
            "resumption", "zerortt" -> {
                val ticket = host.firstTicket(peer, options, urls.first(), downloads)
                val rest = urls.drop(1)
                if (test == "resumption") {
                    host.connection(peer, options.withResumption(QuicResumption.Resume(ticket))) {
                        printLine("resumption=${it.handshake.resumption}")
                        it.downloadAll(rest, downloads, ReceivedBytes())
                    }
                } else {
                    host.zeroRtt(peer, options, ticket, rest, downloads)
                }
            }
            // A new connection per file: the handshake is what the loss/corruption is aimed at.
            "multiconnect" ->
                urls.forEach { url ->
                    host.connection(peer, options) { it.download(url, downloads, ReceivedBytes()) }
                }
            else ->
                when (mode) {
                    ClientMode.Plain -> host.connection(peer, options) { it.downloadAll(urls, downloads, ReceivedBytes()) }
                    ClientMode.ActiveMigration ->
                        host.downloadAllMigrating(
                            peer,
                            options,
                            urls,
                            downloads,
                        )
                }
        }
        0
    } catch (e: Exception) {
        host.reportError("client failed: $e")
        e.stackTraceToString().lineSequence().forEach(host::reportError)
        1
    }
}

/**
 * For a client process about to exit: stops the process's client loops, which frees every connection on them, a failed
 * connect's still in its draining period too, so its qlog and key log are written out whole.
 */
internal suspend fun freeClientConnections() = OnSetupLane.run { sharedSets() }.forEach { it.closeAndJoin() }

/** Where responses are written: `DOWNLOADS/<path>`. */
internal class Downloads(
    private val host: InteropHost,
    private val directory: String,
) {
    fun create(url: InteropUrl): InteropDownload = host.create(directory.trimEnd('/') + "/" + url.path.trimStart('/'))
}

/**
 * One candidate, so the 0-RTT block below runs exactly once: a raced connect runs it once per attempt
 * (see [QuicResumption.ResumeWithEarlyData]), and the streams it hands out must be the winner's.
 */
private suspend fun singleCandidate(url: InteropUrl): Dial.Endpoints {
    val address =
        when (val host = Host(url.host)) {
            is Host.Literal -> host.address
            is Host.Name ->
                when (val resolution = HostResolver.platform().resolve(host)) {
                    is Resolution.Resolved -> resolution.candidates.first()
                    is Resolution.NoAddress -> throw IllegalStateException("${url.host} has no address")
                    is Resolution.Failed -> throw IllegalStateException("${url.host} did not resolve: ${resolution.why}")
                }
        }
    return candidatesDial(listOf(SocketAddress(address, Port(url.port))), identity = url.host)
}

/**
 * One connection running [block] in `connectQuic`'s block form. A connection that never connected, or a block that
 * failed, prints the connection's statistics and keeps its replay trace.
 */
private suspend fun <T> InteropHost.connection(
    peer: Dial,
    options: QuicClientOptions,
    block: suspend (QuicConnection) -> T,
): T {
    val capture = connectionCapture()
    val connect =
        try {
            connectQuicOnCore(peer, capture.options(options), TransportConfig.Default.leaked(), CONNECT_TIMEOUT) { connection ->
                try {
                    block(connection)
                } catch (failure: Exception) {
                    if (failure !is CancellationException) {
                        printConnectionState("FAILURE", connection)
                        withContext(Dispatchers.IO) { flushOutput() }
                    }
                    throw failure
                }
            }
        } catch (failure: Exception) {
            capture.keep()
            throw failure
        }
    return when (connect) {
        is QuicConnect.Connected -> connect.value.also { capture.discard() }
        is QuicConnect.NotConnected -> {
            capture.keep()
            throw IllegalStateException("not connected: $connect")
        }
    }
}

/** A session cache that hands the first ticket a server issues to [issued]. */
private class FirstTicket : QuicSessionCache {
    val issued = CompletableDeferred<QuicSessionTicket>()

    override suspend fun take(server: QuicSessionKey): QuicSessionTicketState = QuicSessionTicketState.NotIssued

    override suspend fun keep(
        server: QuicSessionKey,
        ticket: QuicSessionTicket,
    ) {
        issued.complete(ticket)
    }

    override suspend fun restore(
        server: QuicSessionKey,
        ticket: QuicSessionTicket,
    ) = Unit
}

/** The first connection of `resumption` and `zerortt`: it fetches [url] and answers the ticket the server issued. */
private suspend fun InteropHost.firstTicket(
    peer: Dial,
    options: QuicClientOptions,
    url: InteropUrl,
    downloads: Downloads,
): QuicSessionTicket {
    val cache = FirstTicket()
    return connection(peer, options.withSessionStore(QuicSessionStore.Supplied(cache))) {
        it.download(url, downloads, ReceivedBytes())
        withTimeout(10.seconds) { cache.issued.await() }
    }
}

/** Every request is written in the first flight as 0-RTT; the responses are read once connected. */
private suspend fun InteropHost.zeroRtt(
    peer: Dial,
    options: QuicClientOptions,
    ticket: QuicSessionTicket,
    urls: List<InteropUrl>,
    downloads: Downloads,
) {
    val early = CompletableDeferred<List<Pair<InteropUrl, QuicReceiveStream>>>()
    val offer =
        QuicResumption.ResumeWithEarlyData(ticket) {
            val opened =
                urls.map { url ->
                    val (send, receive) = open().getOrElse { throw IllegalStateException("no stream for ${url.path}: $it") }
                    val request = requestOf(url, bufferFactory)
                    val written =
                        try {
                            send.seam.write(request, SendEnd.Finish, Deadline.Within(30.seconds))
                        } finally {
                            request.freeIfNeeded()
                        }
                    when (written) {
                        StreamWrite.Written -> Unit
                        is StreamWrite.NotWritten -> throw IllegalStateException("the request for ${url.path} was not sent: $written")
                    }
                    url to receive
                }
            early.complete(opened)
        }
    connection(peer, options.withResumption(offer)) { connection ->
        val opened = withTimeout(30.seconds) { early.await() }
        printLine("resumption=${connection.handshake.resumption}")
        coroutineScope {
            opened.map { (url, stream) -> async { receive(stream, url, downloads, ReceivedBytes()) } }.awaitAll()
        }
    }
}

/** A request's bytes in native memory from [factory], ready to send. */
private fun requestOf(
    url: InteropUrl,
    factory: BufferFactory,
) = factory.allocate((url.path.length + REQUEST_FRAME).bytes).apply {
    writeText("GET ${url.path}\r\n")
    resetForRead()
}

/** `GET ` and `\r\n` around the path. */
private const val REQUEST_FRAME = 6

/**
 * Bytes of response bodies received so far, across every stream of one connection. Each stream's reader is held at
 * [pace] after each chunk: never with [ReadPace.Free], at each move's threshold until the move is made with [MovePace].
 */
internal class ReceivedBytes(
    private val pace: ReadPace = ReadPace.Free,
) {
    private val total = AtomicLong(0L)

    fun add(count: Int) {
        total.addAndFetch(count.toLong())
    }

    fun total(): Long = total.load()

    /** A reader's turn after a chunk: returns once every threshold the bytes so far crossed is moved past. */
    suspend fun paced() = pace.reached(total())
}

/** Where a reader of a response waits, given the bytes received so far. */
internal sealed interface ReadPace {
    suspend fun reached(total: Long)

    /** Nowhere: the reader reads on. */
    object Free : ReadPace {
        override suspend fun reached(total: Long) = Unit
    }
}

/** The connection's statistics and whether it is open, each line prefixed with [tag] and given to [print]. */
internal suspend fun printConnectionState(
    tag: String,
    connection: QuicConnection,
    print: suspend (String) -> Unit = ::printLine,
) {
    print("$tag life ${connection.life()}")
    print("$tag stats ${connection.stats()}")
}

/**
 * One line on standard output, written by a worker. A connection's handler runs on its loop's thread, and a write to
 * standard output waits for the stream's lock when another thread is writing: a loop only waits in its poller.
 */
internal suspend fun printLine(line: String) = withContext(Dispatchers.IO) { println(line) }

/**
 * Reads [stream] to its end into [chunks], taking [received]'s pace after each chunk; answers why the reads ended. The
 * file is written by a worker ([receive]): a read's block runs on the loop's thread, and a file write is blocking.
 */
private suspend fun readAll(
    stream: QuicReceiveStream,
    chunks: Channel<ByteArray>,
    received: ReceivedBytes,
): ScopedRead.NoData {
    while (true) {
        var chunk = ByteArray(0)
        stream.seam
            .read { bytes ->
                val count = bytes.remaining()
                chunk = bytes.readByteArray(count)
                received.add(count)
            }.fold({ }, { return it })
        chunks.send(chunk)
        received.paced()
    }
}

internal suspend fun QuicConnection.downloadAll(
    urls: List<InteropUrl>,
    downloads: Downloads,
    received: ReceivedBytes,
) {
    // The multiplexing test asks for thousands of files: open them as fast as the peer's stream limit
    // lets, but keep the number of reads in flight bounded.
    val inFlight = Semaphore(100)
    coroutineScope {
        urls.map { url -> async { inFlight.withPermit { download(url, downloads, received) } } }.awaitAll()
    }
}

/**
 * One request on a stream of its own. At the peer's stream limit the open waits for its MAX_STREAMS
 * (an open's `wait` defaults to UntilClosed): the multiplexing test asks for far more files than a peer
 * allows streams at once (msquic grants 100), and credit for a finished stream returns only once the peer has seen it
 * finish.
 */
private suspend fun QuicConnection.download(
    url: InteropUrl,
    downloads: Downloads,
    received: ReceivedBytes,
) {
    openStream {
        val request = requestOf(url, this@download.bufferFactory)
        val written =
            try {
                send.seam.write(request, SendEnd.Finish, Deadline.UntilClosed)
            } finally {
                request.freeIfNeeded()
            }
        when (written) {
            StreamWrite.Written -> Unit
            is StreamWrite.NotWritten -> throw IllegalStateException("the request for ${url.path} was not sent: $written")
        }
        receive(receive, url, downloads, received)
    }.getOrElse { throw IllegalStateException("no stream for ${url.path}: $it") }
}

/** Chunks of a response waiting for the file's writer. */
private const val DOWNLOAD_QUEUE = 16

private suspend fun receive(
    stream: QuicReceiveStream,
    url: InteropUrl,
    downloads: Downloads,
    received: ReceivedBytes,
) {
    // One worker per file creates it, writes the chunks in the order they arrive and closes it: no thread hop per chunk
    // on the reading side, and the queue's bound keeps a slow disk from buffering a whole response.
    val end =
        coroutineScope {
            val chunks = Channel<ByteArray>(DOWNLOAD_QUEUE)
            launch(Dispatchers.IO) {
                val out = downloads.create(url)
                try {
                    for (chunk in chunks) out.write(chunk)
                } finally {
                    out.close()
                }
            }
            try {
                readAll(stream, chunks, received)
            } finally {
                chunks.close()
            }
        }
    when (end) {
        ScopedRead.End.PeerFinished -> Unit
        is ScopedRead.End.PeerReset, is ScopedRead.End.ConnectionEnded, ScopedRead.DeadlinePassed, is ScopedRead.Broken,
        is ScopedRead.EndedShort,
        ->
            throw IllegalStateException("the response for ${url.path} ended $end")
    }
}
