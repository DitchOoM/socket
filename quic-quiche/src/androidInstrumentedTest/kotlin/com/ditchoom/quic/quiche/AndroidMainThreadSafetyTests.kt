@file:OptIn(ExperimentalDatagramApi::class, com.ditchoom.http.ExperimentalHttpApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StrictMode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.io.read
import com.ditchoom.io.retainAll
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.network.CellularStandby
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.listNetworkInterfaces
import com.ditchoom.network.open
import com.ditchoom.network.shared
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.forServer
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.quic.write
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.connect
import com.ditchoom.tcp.connectTcp
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.HostResolver
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Every public operation, called from the real Android main thread, must suspend rather than block it.
 *
 * Each scenario runs on the main looper (a dispatcher over `Handler(Looper.getMainLooper())`) under a
 * `StrictMode.ThreadPolicy` with `detectAll()`: disk reads and writes, network calls (DNS included),
 * unbuffered I/O and custom slow calls on the main thread are all violations. API 28+ collects them
 * through `penaltyListener` and fails the test with each violation's stack; below 28 there is no
 * listener, so the policy is `penaltyDeath()` and a violation kills the test process — loudly.
 *
 * The desktop JVM counterpart is `:testsuite:mainThreadSafetyTest` (BlockHound). Unlike that
 * suite, the instrumented tests of a module share one process, so the one-time work of a first use (the
 * native library load) is covered here only when this class happens to run first; everything a
 * connection does on every use is covered regardless.
 */
@RunWith(AndroidJUnit4::class)
class AndroidMainThreadSafetyTests {
    private val h3Options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("h3")))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
    private val transport = TransportConfig.Default.leaked().withBufferFactory(BufferFactory.deterministic())
    private lateinit var tls: QuicTlsConfig

    /**
     * The test's own I/O, before any scenario: extracting the bundled certificate files, and the buffer
     * library's one-time native load on its first native-memory allocation (the test allocates its
     * payloads on the main thread; that is the buffer library's call, not this library's).
     */
    @Before
    fun prepareOffTheMainThread() {
        tls = AndroidTestCerts.tlsConfig
        BufferFactory.deterministic().allocate(1.bytes).freeIfNeeded()
    }

    @Test
    fun tcpServerBindAcceptAndClientRoundTrip() =
        onMainThread {
            val server =
                TcpListener.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), ServerTls.Plaintext).orReturn {
                    error("not bound: $it")
                }
            val served = CompletableDeferred<Unit>()
            val echo =
                launch {
                    server.serve {
                        val request = read { readString() }.orReturn { error("no request: $it") }
                        write { writeText("echo:$request") }.getOrElse { error("not written: $it") }.also { served.complete(Unit) }
                    }
                }
            connectTcp(Dial("localhost", server.port), ClientTls.Plaintext) {
                val socket = this
                socket.write { writeText("hello") }.getOrElse { error("not written: $it") }
                assertEquals("echo:hello", socket.read { readString() }.orReturn { error("no reply: $it") })
            }.orReturn { error("no connection: $it") }
            served.await()
            echo.cancelAndJoin()
            server.stopAccepting()
        }

    @Test
    fun tlsClientRoundTripAndVerifyingConnect() {
        val server = LoopbackTlsEchoServer()
        try {
            onMainThread {
                connectTcp(
                    Dial("localhost", server.port),
                    TlsConfig.Insecure,
                    config =
                        TransportConfig.Default
                            .leaked(),
                ) {
                    val socket = this
                    socket.write { writeText("hello") }.getOrElse { error("not written: $it") }
                    assertEquals("echo:hello", socket.read { readString() }.orReturn { error("no reply: $it") })
                }.orReturn { error("no connection: $it") }
                // The default config verifies, so it must reject the self-signed peer — after loading the
                // platform trust store, which is the part that must not happen on the main thread.
                assertFails {
                    connectTcp(
                        Dial("localhost", server.port),
                        TlsConfig.Default,
                        config =
                            TransportConfig.Default
                                .leaked(),
                    ) {
                        val socket = this
                        socket.write { writeText("hello") }.getOrElse { error("not written: $it") }
                        socket.read { readString() }.orReturn { error("no reply: $it") }
                    }.orReturn { error("no connection: $it") }
                }
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun udpBindConnectSendReceiveClose() =
        onMainThread {
            val server = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val client = UdpSocket.connect(Dial("localhost", server.localAddress.port.number))
            try {
                client.send(text("ping"))
                val request = assertIs<CopiedReceive.Received>(server.receiveCopied())
                server.send(request.datagram.peer, text("pong"))
                request.datagram.payload.freeIfNeeded()
                val reply = assertIs<CopiedReceive.Received>(client.receiveCopied())
                assertEquals("pong", reply.datagram.payload.let { it.readText(it.remaining()) })
                reply.datagram.payload.freeIfNeeded()
            } finally {
                client.close()
                server.close()
            }
        }

    @Test
    fun resolveAHostname() =
        onMainThread {
            HostResolver.platform().resolve(Host("localhost") as Host.Name)
            UdpSocket.resolve(Host("localhost"), Port(9)).getOrElse { error("$it") }
        }

    @Test
    fun mintACertificateOpenAndShareAMonitorAndListInterfaces() =
        onMainThread {
            // Key generation reads the entropy source; the monitor registers a ConnectivityManager
            // callback; the interface scan is a kernel round trip. Each suspend entry point moves its own
            // work off the main thread.
            assertIs<PeerCertificateSupport.Available>(Quiche.peerCertificates).mint().close()
            NetworkMonitor.open().close()
            NetworkMonitor.shared()
            listNetworkInterfaces()
            // Not suspend, and needs no replacement: processDefault() only reads a lazily built holder
            // (a MutableStateFlow), and a hold's register and release are ConnectivityManager binder
            // calls, no disk or network I/O. Checked here so that stays true.
            CellularStandby.processDefault().hold().close()
        }

    @Test
    fun http3ServerAndRequest() =
        onMainThread {
            bindHttp3(
                Quiche,
                BindTo.Ephemeral,
                tls,
                quicOptions = h3Options.forServer(),
                config = transport,
            ) {
                val server = this
                coroutineScope {
                    launch { server.serve { respond(ResponseHead(Status(204), HttpVersion.Http3, Fields.Empty)) } }
                    val status =
                        connectHttp3(Quiche, Origin.Https("localhost", port), h3Options, transport.withConnectTimeout(10.seconds)) {
                            val response =
                                request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/")))
                            try {
                                response.body
                                    .retainAll(64.MiB)
                                    .orReturn { throw AssertionError("body: $it") }
                                    .use { it.contiguous() }
                                    .freeIfNeeded()
                                response.status.code
                            } finally {
                                response.close()
                            }
                        }.getOrElse { fail("not connected: $it") }
                    assertEquals(204, status)
                    server.stopAccepting()
                }
            }.getOrElse { fail("not serving: $it") }
        }

    private fun text(s: String): PlatformBuffer =
        BufferFactory.deterministic().allocate((s.length.coerceAtLeast(1)).bytes).apply {
            writeText(s)
            resetForRead()
        }

    /**
     * Runs [block] on the Android main thread under a StrictMode policy that detects everything, and
     * fails with every violation it reported. The caller (the instrumentation thread) only waits.
     */
    private fun onMainThread(
        timeout: Duration = 60.seconds,
        block: suspend CoroutineScope.() -> Unit,
    ) {
        // kotlin.test finds its asserter through ServiceLoader (a disk read) on first use: the test's own
        // I/O, done here rather than on the main thread in the middle of a scenario.
        kotlin.test.asserter
        val mainHandler = Handler(Looper.getMainLooper())
        val main = Executor { mainHandler.post(it) }.asCoroutineDispatcher()
        val violations = ConcurrentLinkedQueue<Throwable>()
        recordedBlocking {
            withContext(main) {
                if (Looper.myLooper() != Looper.getMainLooper()) fail("not on the main thread")
                val previous = StrictMode.getThreadPolicy()
                StrictMode.setThreadPolicy(strictPolicy(violations))
                try {
                    withTimeout(timeout) { block() }
                } finally {
                    StrictMode.setThreadPolicy(previous)
                }
            }
        }
        // The main thread hands its violations over when its current message ends; let the looper drain
        // and the listener's executor run before reading them.
        val drained = CountDownLatch(1)
        mainHandler.post { drained.countDown() }
        drained.await(5, TimeUnit.SECONDS)
        Thread.sleep(VIOLATION_DELIVERY_MS)
        if (violations.isNotEmpty()) {
            val report = violations.joinToString("\n\n") { it.stackTraceToString() }
            throw AssertionError("${violations.size} StrictMode violation(s) on the main thread:\n$report")
        }
    }

    private fun strictPolicy(violations: ConcurrentLinkedQueue<Throwable>): StrictMode.ThreadPolicy {
        val builder = StrictMode.ThreadPolicy.Builder().detectAll()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.penaltyListener(Executor { it.run() }) { violation -> violations += violation }
        } else {
            builder.penaltyLog().penaltyDeath()
        }
        return builder.build()
    }

    /**
     * A JDK TLS server on a background thread, presenting the bundled test certificate: test
     * scaffolding, not the API under test, and built before the main thread is involved.
     */
    private class LoopbackTlsEchoServer : AutoCloseable {
        // Loopback, where the clients dial: a wildcard listener can share its port with another process's 127.0.0.1-only one on macOS.
        private val socket =
            serverContext().serverSocketFactory.createServerSocket(
                0,
                50,
                InetAddress.getByName("127.0.0.1"),
            ) as SSLServerSocket
        val port: Int = socket.localPort

        init {
            thread(isDaemon = true, name = "loopback-tls-echo") {
                while (!socket.isClosed) {
                    val peer = runCatching { socket.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) {
                        runCatching {
                            peer.use {
                                val buffer = ByteArray(5)
                                val n = it.getInputStream().read(buffer)
                                it.getOutputStream().apply {
                                    write("echo:".toByteArray() + buffer.copyOf(n))
                                    flush()
                                }
                                it.getInputStream().read()
                            }
                        }
                    }
                }
            }
        }

        override fun close() = socket.close()

        private companion object {
            fun serverContext(): SSLContext {
                val certificate =
                    java.io.File(AndroidTestCerts.path("cert.crt")).inputStream().use {
                        CertificateFactory.getInstance("X.509").generateCertificate(it)
                    }
                val pem = java.io.File(AndroidTestCerts.path("cert.key")).readText()
                val der =
                    android.util.Base64.decode(
                        pem.lines().filterNot { it.startsWith("-----") }.joinToString(""),
                        android.util.Base64.DEFAULT,
                    )
                val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))
                val password = "loopback".toCharArray()
                val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
                keyStore.setKeyEntry("server", key, password, arrayOf(certificate))
                val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                keyManagers.init(keyStore, password)
                // An empty trust-manager list, not null: null would load the platform trust store here
                // and warm the cache the client must load for itself.
                return SSLContext.getInstance("TLS").apply { init(keyManagers.keyManagers, arrayOf(), null) }
            }
        }
    }

    private companion object {
        const val VIOLATION_DELIVERY_MS = 300L
    }
}
