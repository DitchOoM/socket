package com.ditchoom.http.h3

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Origin
import com.ditchoom.http.Responded
import com.ditchoom.http.h3.client.H3
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.forHttp3Client
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.server.Http3Server
import com.ditchoom.http.h3.server.Http3ServerExchange
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.scaled
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.WebTransportOffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What the HTTP/3 loopback suites share: a platform's cert and skip hook, the failure diagnostics, the QUIC and
 * transport options both ends run with, and the entry points as the suites call them. A suite extends this and adds its
 * tests; each platform subclasses the suite and supplies [testTlsConfig] and [wrapTestBody].
 */
abstract class Http3LoopbackHarness {
    abstract fun testTlsConfig(): QuicTlsConfig

    /**
     * Skip-on-missing-native-lib hook; JVM overrides to translate `UnsatisfiedLinkError` to a skip. [runHttp3LoopbackTest] runs every
     * body inside it.
     */
    protected open suspend fun wrapTestBody(block: suspend () -> Unit): Unit = block()

    /**
     * Per-test failure diagnostics. Fresh per test (kotlin.test constructs the class per test method),
     * dumped by [runHttp3LoopbackTest] on any failure and silent otherwise — see
     * [Http3LoopbackDiagnostics] for why this exists.
     */
    internal val diagnostics = Http3LoopbackDiagnostics()

    /**
     * Where [Http3LoopbackDiagnostics.report] goes on a failure. `println` reaches the test XML's
     * `system-out` on every host platform, which CI already uploads. Android overrides this: an
     * instrumented test's stdout does NOT reach the Gradle-side test XML, so there the report goes to
     * logcat, which the emulator workflow captures.
     */
    internal open fun emitDiagnostics(report: String) = println(report)

    // `.forHttp3Server()` / `.forHttp3Client()` are applied to match exactly what the production
    // bindHttp3 / connectHttp3 entry points apply at their boundary: the loopback SERVER
    // here is built on a raw QuicListener.bind, so without it it would run a transport config production never
    // uses (no incoming unidirectional streams on a client, QUIC's abort codes instead of HTTP/3's).
    //
    // trace: deterministic-replay capture (RFC_DETERMINISTIC_SIMULATION.md §5) into
    // [diagnostics]'s in-memory ring, dumped only when a test fails. BOTH ends are captured because
    // the failure this answers — a client-side connection close carrying the
    // NoError fallback (API-35 emulator, run 31027926910) — is exactly the question "did the client
    // die on its own, or did the server tear it down?". The single-sink convenience constructor is
    // deliberate on the server: every accepted connection interleaves onto one buffer, which is
    // aggregate diagnostics rather than per-connection replay, and interleaving is what shows which
    // end stopped first.
    internal val serverQuicOptions =
        QuicServerOptions.Default
            .withIdleTimeout(
                (IdleTimeout.After.of(10.seconds.scaled) as IdleTimeout.After.Made.Ok).timeout,
            ).withTrace(Tracing.Captured(QuicTraceCapture.sharing(diagnostics.serverSink)))
            .forHttp3Server()

    internal val clientQuicOptions =
        QuicClientOptions.Default
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout(
                (IdleTimeout.After.of(10.seconds.scaled) as IdleTimeout.After.Made.Ok).timeout,
            ).withTrace(Tracing.Captured(QuicTraceCapture.sharing(diagnostics.clientSink)))
            .forHttp3Client()

    // QUIC stream I/O is zero-copy: it reads each buffer's native address. On Kotlin/Native,
    // BufferFactory.Default allocates heap (no native memory), so frame/body buffers MUST come from
    // a native-memory-backed factory (deterministic()) — the same choice QuicServerTestSuite and the
    // live interop test make. Both the client (connectHttp3's bootstrap + request frames) and
    // the server (Http3LoopbackServer) allocate through this.
    internal val connectionOptions = TransportConfig.Default.withBufferFactory(BufferFactory.deterministic())

    /** A native-memory (zero-copy-safe) buffer holding [s] as UTF-8, positioned for reading. */
    internal fun textBuffer(s: String): PlatformBuffer =
        BufferFactory.deterministic().allocate((s.length.coerceAtLeast(1)).bytes).apply {
            writeText(s, Utf8.Strict)
            resetForRead()
        }

    /**
     * Hold the client's HTTP/3 connection open until the server-side [signal] the test asserts on has
     * actually arrived, or until a bounded deadline expires (issue #305).
     *
     * Replaces a fixed `delay(300) // let the WT_CLOSE_SESSION capsule + FIN flush before teardown`.
     * The call sites sit at the end of a `connectHttp3` block, and leaving that block tears the
     * QUIC connection down — so a capsule the session has queued but whose datagram the driver has not
     * flushed yet dies with the connection, and the server never sees the close. The `CompletableDeferred`
     * the assertion already reads is exactly the "it arrived" evidence, so wait for THAT instead of
     * guessing how long a loaded runner needs to flush.
     *
     * The timeout is swallowed **on purpose**: the assertion after the block does its own bounded
     * `serverClose.await()`, so a genuinely lost capsule fails exactly as it did before this change,
     * while the common case now costs a round trip instead of a flat 300 ms.
     */
    internal suspend fun awaitServerObserved(signal: CompletableDeferred<*>) {
        withTimeoutOrNull(5.seconds.scaled) { signal.await() }
    }

    // --- the 5.0 entry points as this suite calls them: a connect or serve that answers why not fails the test ---

    /** [com.ditchoom.http.h3.client.connectHttp3], its block's value, or the test fails with why there is none. */
    internal suspend fun <R> connectHttp3(
        hostname: String,
        port: Int,
        quicOptions: QuicClientOptions,
        connectionOptions: TransportConfig,
        timeout: Duration,
        webTransport: WebTransportUse = WebTransportUse.Off,
        block: suspend Http3Connection.() -> R,
    ): R =
        com.ditchoom.http.h3.client
            .connectHttp3(
                Quiche,
                Origin.Https(hostname, port),
                quicOptions,
                connectionOptions.withConnectTimeout(timeout),
                webTransport = webTransport,
                block = block,
            ).getOrElse { fail("HTTP/3 client to $hostname:$port not connected: $it") }

    /** [com.ditchoom.http.h3.server.bindHttp3], its block's value, or the test fails with why nothing is served. */
    internal suspend fun <R> bindHttp3(
        port: Int,
        tlsConfig: QuicTlsConfig,
        quicOptions: QuicServerOptions,
        connectionOptions: TransportConfig,
        qpackCapacity: Long = 0,
        webTransport: WebTransportUse = WebTransportUse.Off,
        onWebTransport: suspend (WebTransportOffer) -> Unit = {},
        onRequest: suspend Http3ServerExchange.() -> Responded,
        block: suspend Http3Server.() -> R,
    ): R =
        com.ditchoom.http.h3.server
            .bindHttp3(
                Quiche,
                tls = tlsConfig,
                at = bindToOf(port),
                quicOptions = quicOptions,
                config = connectionOptions,
                options = Http3ServerOptions.Default.withQpackCapacity(qpackCapacity.bytes).withWebTransport(webTransport),
                onWebTransport = onWebTransport,
                onRequest = onRequest,
                block = block,
            ).getOrElse { fail("HTTP/3 server not serving: $it") }

    /**
     * A raw QUIC server on [port] (both families) whose [LoopbackQuicServer.connections] hands every connection to
     * a handler, while [block] runs; the listener closes when [block] ends.
     */
    internal suspend fun <R> withLoopbackQuicServer(
        port: Int,
        tlsConfig: QuicTlsConfig,
        quicOptions: QuicServerOptions,
        alpn: Alpn = H3,
        block: suspend LoopbackQuicServer.() -> R,
    ): R =
        bindQuic(Quiche, bindToOf(port), alpn, tlsConfig, quicOptions) {
            val listener = this
            coroutineScope { LoopbackQuicServer(listener, this).block() }
        }.getOrElse { fail("QUIC server not serving: $it") }

    /**
     * HTTP/3 loopback test runner with a wall-clock timeout, mirroring `:quic`'s `runQuicTest`:
     * [runTest] gives the right per-platform [TestResult] shape (Unit on JVM/K-N), and the body runs on
     * [Dispatchers.Default] so real QUIC I/O and real timing work (no virtual-time fast-forward).
     *
     * The body runs inside [wrapTestBody], here and not in each test: a suite that forgot to ask met a platform with no QUIC engine as a
     * failure (alpha19's UDP tunnel suite on tvOS and watchOS), and now there is nothing to forget.
     *
     * On ANY failure it emits [Http3LoopbackDiagnostics.report] before rethrowing, so the failure carries
     * the step it reached and both ends' QUIC traces instead of a bare
     * a bare connection close. On host platforms that lands in the test XML's
     * `system-out`; on Android [Http3LoopbackHarness.emitDiagnostics] routes it to logcat instead.
     */
    internal fun runHttp3LoopbackTest(
        timeout: Duration = 30.seconds.scaled,
        block: suspend CoroutineScope.() -> Unit,
    ): TestResult =
        recordedTest(timeout = timeout + 15.seconds.scaled) {
            withContext(Dispatchers.Default) {
                try {
                    withTimeout(timeout) { wrapTestBody { block() } }
                    // A body that passed can still be a failed test: a harness coroutine under a
                    // SupervisorJob that died uncaught fails runTest at its END, after this try, with a
                    // bare stack — the 2026-08-20 API-29 shape, where the report existed and was never
                    // printed. The harness records those (Http3LoopbackDiagnostics.recordUncaught), so
                    // fail HERE, through the report, before runTest's collector gets to.
                    if (diagnostics.hasUncaught) {
                        throw AssertionError("the test body passed, but a harness coroutine died uncaught — see the report")
                    }
                } catch (t: Throwable) {
                    val report = diagnostics.report(t)
                    // Emitted AND folded into the exception, because those two land in different places and
                    // only one of them survives CI. emitDiagnostics writes to system-out (logcat on
                    // Android), which reaches the test XML — but a CI job log shows the exception, and the
                    // XML is clobbered outright by the JNI->FFM re-run. A WebTransport timeout on the Linux
                    // lane was diagnosed from nothing but `TimeoutCancellationException at
                    // JvmHttp3LoopbackTest.kt:34` for exactly this reason: the report existed and nobody
                    // could see it. Same fix `withTracedQuicConnection` already applies in :testsuite.
                    emitDiagnostics(report)
                    // AssertionError, not the original: a TimeoutCancellationException IS a
                    // CancellationException, and rethrowing one here lets the surrounding machinery treat a
                    // real failure as an ordinary cancellation. At the outermost test boundary a
                    // cancellation is a failure, so naming it as one costs nothing and keeps the report
                    // attached to the thing CI prints. The original stays as the cause.
                    throw AssertionError(report, t)
                }
            }
        }
}

/** Every local address on [port]; 0 asks the system for one. */
internal fun bindToOf(port: Int): BindTo = if (port == 0) BindTo.Ephemeral else BindTo.anyAddress(Port(port))

/** A raw QUIC listener as [Http3LoopbackHarness]'s tests drive it: its port, and its connections to a handler. */
internal class LoopbackQuicServer(
    private val listener: QuicListener,
    scope: CoroutineScope,
) : CoroutineScope by scope {
    val port: Int get() = listener.port.number

    /** Runs [handler] for every connection until the listener closes. */
    suspend fun connections(handler: suspend QuicConnection.() -> Unit) = listener.serve(handler = handler)
}
