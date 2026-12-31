@file:OptIn(
    com.ditchoom.http.InternalHttpApi::class,
    com.ditchoom.http.ExperimentalHttpApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.http.client.HttpBindingApi::class,
)
@file:Suppress("DEPRECATION") // TransportConfig.tls: SocketTransport's only way to dial TLS in this release

package com.ditchoom.benchmark.android

import android.content.Context
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.http.Authority
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.Scheme
import com.ditchoom.http.Status
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.HttpOrigin
import com.ditchoom.http.client.Route
import com.ditchoom.http.client.http
import com.ditchoom.http.h2.H2Client
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.io.readEach
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Submit
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.HostResolver
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.TrustedRoots
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.ExperimentalCronetEngine
import org.chromium.net.RequestFinishedInfo
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** The protocol a comparison runs: both stacks speak the same one to the same server. */
internal enum class Proto(
    val alpn: String,
) {
    H1("http/1.1"),
    H2("h2"),
    H3("h3"),
}

/**
 * Where the server is. Both stacks present and verify [NAME] (the committed self-signed bench.test certificate, trusted
 * through the test app's network security config and, for QUIC, pinned as the anchor), and both map it to [address].
 */
internal class CompareTarget(
    val address: String,
    val port: Int,
    /** False for cleartext: HTTP/1.1, and HTTP/2 with prior knowledge (h2c, this library only). */
    val tls: Boolean = true,
    /** IoTuning.readBufferSize for this library's TCP reads; null keeps the library default. */
    val readBufferSize: Int? = null,
) {
    val authority: String get() = "$NAME:$port"

    /** This library's transport config: the name resolution, and the read size when [readBufferSize] sets one. */
    fun config(): TransportConfig {
        val base = TransportConfig.Default.withNameResolution(resolution())
        return readBufferSize?.let { base.withIo(base.io.withReadBufferSize(it.bytes)) } ?: base
    }

    /** TLS offering [alpn] (platform trust), or cleartext. */
    fun tlsFor(alpn: ApplicationProtocol): ClientTls =
        if (tls) TlsConfig.Default.withApplicationProtocols(listOf(alpn)) else ClientTls.Plaintext

    /** The TCP options of every connection: TCP_NODELAY. */
    val options: TcpOptions = TcpOptions.Default

    companion object {
        const val NAME = "bench.test"
    }
}

/** One connection's worth of HTTP through one stack. */
internal interface CompareClient : AutoCloseable {
    val label: String

    /** `GET [path]`; answers the body's length. */
    suspend fun get(path: String): Long
}

/** [CompareTarget.NAME] resolves to the target's address, for this library's connects. */
internal fun CompareTarget.resolution(): NameResolution =
    NameResolution.Via(
        HostResolver { host ->
            if (host.toString() == CompareTarget.NAME) {
                Resolution.Resolved(listOf(IpAddress(address)))
            } else {
                Resolution.NoAddress(host)
            }
        },
    )

/**
 * This library's HTTP/3: one [Http3Connection] from `connectHttp3` with the default options but the pinned
 * anchor, held open by a thread of its own. [store] is where its session ticket goes: [QuicSessionStore.NotKept] for a
 * full handshake, the default for a resumed one.
 */
internal class OursH3Client(
    target: CompareTarget,
    anchorPem: String,
    store: QuicSessionStore = QuicSessionStore.Default,
) : CompareClient {
    override val label = "ours-h3"
    private val authority = target.authority
    private val ready = CompletableDeferred<Http3Connection>()
    private val stop = CompletableDeferred<Unit>()
    private val holder =
        thread(name = "h3-holder", isDaemon = true) {
            try {
                runBlocking(Dispatchers.IO) {
                    val outcome =
                        connectHttp3(
                            Quiche,
                            Origin.Https(CompareTarget.NAME, target.port),
                            QuicClientOptions.Default
                                .withCertificateCheck(
                                    CertificateCheck.Required.Default.withRoots(
                                        TrustedRoots.only(anchorPem.toReadBuffer()).getOrElse { error("$it") },
                                    ),
                                ).withSessionStore(store),
                            TransportConfig.Default.withNameResolution(target.resolution()).withConnectTimeout(24.hours),
                        ) {
                            ready.complete(this)
                            stop.await()
                        }
                    outcome.fold({}, { ready.completeExceptionally(IllegalStateException("h3 connect: $it")) })
                }
            } catch (t: Throwable) {
                ready.completeExceptionally(t)
            }
        }
    private val connection: Http3Connection = runBlocking { ready.await() }

    override suspend fun get(path: String): Long {
        val response = connection.request(Http3Request(method = Method.Get, authority = Authority(authority), path = RequestTarget(path)))
        check(response.status == Status.Ok) { "status ${response.status}" }
        var total = 0L
        try {
            response.body.readEach {
                total += remaining
                skip()
            }
            return total
        } finally {
            response.close()
        }
    }

    override fun close() {
        stop.complete(Unit)
        holder.join(10_000)
    }
}

/**
 * This library's HTTP/1.1: alpha05's consumer [HttpOrigin] client (pooled HTTP/1.1 connections over `TcpConnection.transport`
 * with TLS, ALPN http/1.1), driven as a generated method drives it: `begin(route)`, the path, `receiveEach`.
 * Concurrent calls each take a pooled connection (HTTP/1.1 has no multiplexing).
 */
internal class OursH1Client(
    private val target: CompareTarget,
) : CompareClient {
    override val label = "ours-h1"
    private val route = Route(Method.Get, ReplaySafety.Safe)
    private val owner = ConnectionScope(CoroutineScope(SupervisorJob()))
    private val http =
        owner.http(
            TcpConnection.transport(
                Dial(CompareTarget.NAME, target.port),
                target.tlsFor(ApplicationProtocol("http/1.1")),
                options = target.options,
                config = target.config(),
            ),
            Origin.Http(CompareTarget.NAME, target.port),
            BufferFactory.Default,
        )

    override suspend fun get(path: String): Long {
        var total = 0L
        val result =
            http.call(route) { path(path) }.readLent {
                body.readEach {
                    total += remaining
                    skip()
                }
            }
        check(result is HttpResult.Success) { "h1 GET: $result" }
        return total
    }

    override fun close() {
        runBlocking { owner.shutdown(Shutdown.Immediate) }
    }
}

/**
 * This library's HTTP/2: the `:http2` client machine on a sans-io [Session] over `TcpConnection.transport` with TLS
 * (ALPN h2, the library's TLS preset: platform trust, TCP_NODELAY). Alpha05's consumer `HttpOrigin` client pools HTTP/1.1
 * only, so this is the layer an HTTP/2 pool will drive; each request is one [Op] that opens a stream.
 */
internal class OursH2Client(
    private val target: CompareTarget,
) : CompareClient {
    override val label = if (target.tls) "ours-h2" else "ours-h2c"

    private class Factory(
        private val scheme: Scheme,
    ) : MachineFactory {
        @Volatile lateinit var client: H2Client

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = H2Client(H2Settings.Default, scheme, BufferFactory.managed()).also { client = it }

        override fun verdict(end: Failure): Failure = client.verdict(end)
    }

    /** One GET as an operation: sent on the lane, settled when its response ends. */
    private class Get(
        private val factory: Factory,
        private val session: Session,
        private val head: RequestHead,
    ) : Op(),
        ResponseEvents<ReceivedHead> {
        override fun save(into: CallBuilder) = Unit

        @Volatile var seq = Seq(-1)
        val done = CompletableDeferred<Long>()
        private var status = 0
        private var bytes = 0L

        override fun run(now: Nanos) {
            factory.client.send(head, MessageContent.None, this).fold(
                { },
                { done.completeExceptionally(IllegalStateException("h2 stream refused: busy")) },
                { done.completeExceptionally(IllegalStateException("h2 connection closed")) },
            )
        }

        override fun settled(outcome: OpResult) = Unit

        override fun head(response: ReceivedHead) {
            status = response.status.code
        }

        override fun piece(content: ByteSegments) {
            bytes += content.size.inWholeBytes
            content.close()
        }

        /** The session's end; the exchange's is the one with trailers. Either finishes the call. */
        override fun ended(end: Failure) = ended(end.asEnd(), Fields.Empty)

        override fun ended(
            end: End,
            trailers: Fields,
        ) {
            val ok = end == End.PeerFinished && status == 200
            val first =
                if (ok) {
                    done.complete(
                        bytes,
                    )
                } else {
                    done.completeExceptionally(IllegalStateException("h2 GET ended $end, status $status"))
                }
            if (first && seq.raw >= 0) session.settle(seq, OpResult(0)).let { }
        }
    }

    private val factory = Factory(if (target.tls) Scheme.Https else Scheme.Http)
    private val session = Session(factory, Limits.Default, Reconnect.Never)
    private val scope = CoroutineScope(Dispatchers.Default)
    private val closed =
        scope.async {
            session.runOn(
                TcpConnection.transport(
                    Dial(CompareTarget.NAME, target.port),
                    target.tlsFor(ApplicationProtocol("h2")),
                    options = target.options,
                    config = target.config(),
                ),
            )
        }

    override suspend fun get(path: String): Long {
        val fields = FieldList(BufferFactory.managed())
        fields.add(FieldName("host"), target.authority)
        val op = Get(factory, session, RequestHead(Method.Get, RequestTarget(path), HttpVersion.Http2, fields))
        session.reserve(op, { error("h2 session full") }, { error("h2 session ended $it") }) { op.seq = it }
        check(session.submit(op.seq) == Submit.Queued)
        return op.done.await()
    }

    override fun close() {
        val op =
            object : Op() {
                override fun save(into: CallBuilder) = Unit

                override fun run(now: Nanos) = factory.client.close()

                override fun settled(outcome: OpResult) = Unit

                override fun ended(end: Failure) = Unit
            }
        runBlocking {
            var seq = Seq(-1)
            session.reserve(op, { }, { }) { seq = it }
            if (seq.raw >= 0) session.submit(seq)
            withTimeoutOrNull(10.seconds) { closed.await() }
        }
    }
}

/**
 * Cronet (the bundled Chromium stack): QUIC on for [Proto.H3] with a QUIC hint for the server, so the first request is
 * HTTP/3 without an Alt-Svc round trip; for [Proto.H2] QUIC is off, so the request stays on HTTP/2 over TLS. HTTP/2 is
 * on either way, the HTTP cache off. Every response's negotiated protocol is checked: any other fails the request.
 * Callbacks run on Cronet's network thread (a direct executor): Cronet's fastest configuration, no hand-off charged to it.
 *
 * [connectMetrics] attaches a request-finished listener (connect phase only) and [quicIdleS] shortens QUIC's idle
 * timeout, so a resumed-connection sample really opens a new connection.
 */
internal class CronetClient(
    context: Context,
    target: CompareTarget,
    private val proto: Proto,
    connectMetrics: Boolean = false,
    quicIdleS: Int = 0,
) : CompareClient {
    override val label = "cronet-${proto.alpn}"
    private val base = (if (target.tls) "https://" else "http://") + target.authority

    /** The last request's connection: whether its socket was reused, and its connect time (ms, -1 when unknown). */
    @Volatile var lastReused: Boolean = true

    @Volatile var lastConnectMs: Double = -1.0
    private val finished = java.util.concurrent.LinkedBlockingQueue<RequestFinishedInfo>()

    private val engine: CronetEngine =
        ExperimentalCronetEngine
            .Builder(context)
            .enableQuic(proto == Proto.H3)
            .enableHttp2(proto != Proto.H1)
            .enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISABLED, 0)
            .apply { if (proto == Proto.H3) addQuicHint(CompareTarget.NAME, target.port, target.port) }
            .setExperimentalOptions(experimentalOptions(target, quicIdleS))
            .build()
            .also { e ->
                if (connectMetrics) {
                    (e as ExperimentalCronetEngine).addRequestFinishedListener(
                        object : RequestFinishedInfo.Listener(DIRECT) {
                            override fun onRequestFinished(requestInfo: RequestFinishedInfo) {
                                finished.put(requestInfo)
                            }
                        },
                    )
                }
            }

    val version: String get() = engine.versionString

    /** Waits for the last request's metrics (connect phase). */
    fun awaitMetrics() {
        val info = finished.poll(5, java.util.concurrent.TimeUnit.SECONDS) ?: return
        val m = info.metrics
        lastReused = m.socketReused
        val cs = m.connectStart
        val ce = m.connectEnd
        lastConnectMs = if (cs != null && ce != null) (ce.time - cs.time).toDouble() else -1.0
    }

    override suspend fun get(path: String): Long =
        suspendCancellableCoroutine { continuation ->
            val callback =
                object : UrlRequest.Callback() {
                    private val buffer = ByteBuffer.allocateDirect(READ_CHUNK)
                    private var total = 0L

                    override fun onRedirectReceived(
                        request: UrlRequest,
                        info: UrlResponseInfo,
                        newLocationUrl: String,
                    ) = request.cancel()

                    override fun onResponseStarted(
                        request: UrlRequest,
                        info: UrlResponseInfo,
                    ) {
                        // Cleartext HTTP/1.1 negotiates nothing: any answer but h2/h3 is HTTP/1.1 there.
                        val expected =
                            info.negotiatedProtocol == proto.alpn ||
                                (proto == Proto.H1 && info.negotiatedProtocol != "h2" && info.negotiatedProtocol != "h3")
                        if (expected && info.httpStatusCode == 200) {
                            request.read(buffer)
                        } else {
                            request.cancel()
                            continuation.resumeWithException(
                                IllegalStateException("cronet negotiated '${info.negotiatedProtocol}' status ${info.httpStatusCode}"),
                            )
                        }
                    }

                    override fun onReadCompleted(
                        request: UrlRequest,
                        info: UrlResponseInfo,
                        byteBuffer: ByteBuffer,
                    ) {
                        total += byteBuffer.position()
                        byteBuffer.clear()
                        request.read(byteBuffer)
                    }

                    override fun onSucceeded(
                        request: UrlRequest,
                        info: UrlResponseInfo,
                    ) = continuation.resume(total)

                    override fun onFailed(
                        request: UrlRequest,
                        info: UrlResponseInfo?,
                        error: CronetException,
                    ) = continuation.resumeWithException(error)

                    override fun onCanceled(
                        request: UrlRequest,
                        info: UrlResponseInfo?,
                    ) {
                        if (continuation.isActive) continuation.cancel()
                    }
                }
            val request =
                engine
                    .newUrlRequestBuilder(base + path, callback, DIRECT)
                    .allowDirectExecutor()
                    .disableCache()
                    .build()
            continuation.invokeOnCancellation { request.cancel() }
            request.start()
        }

    override fun close() = engine.shutdown()

    private companion object {
        const val READ_CHUNK = 64 * 1024
        val DIRECT = Executor { it.run() }

        fun experimentalOptions(
            target: CompareTarget,
            quicIdleS: Int,
        ): String {
            val rules = """"HostResolverRules":{"host_resolver_rules":"MAP ${CompareTarget.NAME} ${target.address}"}"""
            val quic = if (quicIdleS > 0) ""","QUIC":{"idle_connection_timeout_seconds":$quicIdleS}""" else ""
            return "{$rules$quic}"
        }
    }
}
