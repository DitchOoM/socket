package com.ditchoom.http.client

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.http.VersionNotSpoken
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.h2.server.bindHttp2
import com.ditchoom.http.server.servedBy
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.bindTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes

/** The public client over real TLS on loopback: the server picks the version in the handshake, and the client speaks it. */
class ClientOverTlsTest {
    private val config = TransportConfig.Default.leaked()
    private val trusting = HttpSettings.Default.withTls(TlsConfig.Insecure)

    @Test
    fun aServerThatPicksH2IsSpokenToInHttp2AndItsCallsShareOneConnection() =
        runBlocking {
            connectionScope(config) {
                // The handlers run side by side: each adds its own, none reads and writes back.
                val streams = ConcurrentLinkedQueue<Int>()
                val server =
                    bindHttp2(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), TlsServerConfig.of(identity()))
                        .servedBy {
                            streams.add(stream.id)
                            respond(ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)) { write { writeText("over h2") }.let { } }
                        }.fold({ it }, { error("$it") })
                val http = httpClient(trusting)
                val url = Url.Https(Origin.Https("127.0.0.1", server.port.number), RequestTarget("/x"))
                val answers = coroutineScope { List(5) { async { http.get(url) { head.version to text() } } }.awaitAll() }
                for (answer in answers) assertEquals(HttpVersion.Http2 to "over h2", answer.success())
                // Five requests on one connection are its streams 1 to 9.
                assertEquals(listOf(1, 3, 5, 7, 9), streams.sorted())
            }
        }

    @Test
    fun aServerThatPicksHttp11OrNothingIsSpokenToInHttp11() =
        runBlocking {
            for (offered in listOf(listOf(ApplicationProtocol("http/1.1")), emptyList())) {
                connectionScope(config) {
                    val owner = this
                    coroutineScope {
                        val listener =
                            owner
                                .bindTcp(
                                    BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                                    config = config,
                                    tls = TlsServerConfig.of(identity()).withApplicationProtocols(offered),
                                ).fold({ it }, { error("$it") })
                        val serving =
                            launch {
                                listener.serve {
                                    readEach {
                                        skip()
                                        this@serve.write { writeText("HTTP/1.1 200 OK\r\ncontent-length: 7\r\n\r\nover h1") }.let { }
                                    }.let { }
                                }
                            }
                        val http = owner.httpClient(trusting)
                        val url = Url.Https(Origin.Https("127.0.0.1", listener.port.number), RequestTarget("/x"))
                        repeat(3) { assertEquals(HttpVersion.Http11 to "over h1", http.get(url) { head.version to text() }.success()) }
                        val only2 = HttpRequest.of(Method.Get, url).withVersions(Versions.Only(HttpVersion.Http2))
                        assertIs<VersionNotSpoken>(assertIs<HttpResult.NotSent>(http.send(only2, Bodies.Text)).why)
                        http.shutdown().let { }
                        serving.cancelAndJoin()
                    }
                }
            }
        }

    /**
     * The server picks HTTP/1.1 for a call that takes HTTP/2 only, so the call is refused and the link, which is up, becomes the pool's.
     * The client is shut down before that connection's pump first runs: its session ends without ever running on the link. The link is
     * closed all the same, which the server sees as the end of its reads.
     */
    @Test
    fun aLinkThePoolTookIsClosedWhenTheClientEndsBeforeItsPumpFirstRuns() =
        runBlocking {
            val pumps = HeldPumps()
            val accepted = AtomicInteger()
            val peerHasIt = CompletableDeferred<Unit>()
            val peerEnded = CompletableDeferred<Unit>()
            connectionScope(config) {
                val owner = this
                coroutineScope {
                    val listener = owner.listening(listOf(ApplicationProtocol("http/1.1")))
                    val serving =
                        launch {
                            listener.serve {
                                accepted.incrementAndGet()
                                peerHasIt.complete(Unit).let { }
                                readEach { skip() }.also { peerEnded.complete(Unit) }.let { }
                            }
                        }
                    val http = owner.httpClient(trusting.withDispatcher(pumps))
                    val url = Url.Https(Origin.Https("127.0.0.1", listener.port.number), RequestTarget("/x"))
                    val only2 = HttpRequest.of(Method.Get, url).withVersions(Versions.Only(HttpVersion.Http2))
                    assertIs<VersionNotSpoken>(assertIs<HttpResult.NotSent>(http.send(only2, Bodies.Text)).why)
                    pumps.firstHeld.await()
                    // The client's handshake is over before the server read the end of it: a link cut now is a refused handshake to the server.
                    withTimeout(1.minutes) { peerHasIt.await() }
                    // Runs up to its wait for the pumps: every session is closed when this line returns, and no pump has run.
                    val shutdown = async(start = CoroutineStart.UNDISPATCHED) { http.shutdown() }
                    pumps.release()
                    shutdown.await().let { }
                    withTimeout(1.minutes) { peerEnded.await() }
                    serving.cancelAndJoin()
                    assertEquals(1, accepted.get(), "the one link the test is about")
                }
            }
        }

    /**
     * The same for a link the server picked HTTP/2 on. The client is cut while the connection's pump is held, so that pump is cancelled
     * before it first runs: the link is closed all the same, and the connection's own memory, which no link reached, is given back.
     */
    @Test
    fun aLinkPickedForHttp2IsClosedWhenTheClientEndsBeforeItsPumpFirstRuns() =
        runBlocking {
            val pumps = HeldPumps()
            val accepted = AtomicInteger()
            val peerHasIt = CompletableDeferred<Unit>()
            val peerEnded = CompletableDeferred<Unit>()
            connectionScope(config) {
                val owner = this
                coroutineScope {
                    val listener = owner.listening(listOf(ApplicationProtocol("h2")))
                    val serving =
                        launch {
                            listener.serve {
                                accepted.incrementAndGet()
                                peerHasIt.complete(Unit).let { }
                                readEach { skip() }.also { peerEnded.complete(Unit) }.let { }
                            }
                        }
                    val http = owner.httpClient(trusting.withDispatcher(pumps))
                    val url = Url.Https(Origin.Https("127.0.0.1", listener.port.number), RequestTarget("/x"))
                    val call = async { http.get(url, Bodies.Text) }
                    pumps.firstHeld.await()
                    // The client's handshake is over before the server read the end of it: a link cut now is a refused handshake to the server.
                    withTimeout(1.minutes) { peerHasIt.await() }
                    // Returns once the dial is over: its connection was aborted and its pump, still held, cancelled.
                    http.shutdown(Shutdown.Immediate).let { }
                    pumps.release()
                    assertIs<HttpResult.NotSent>(call.await())
                    withTimeout(1.minutes) { peerEnded.await() }
                    serving.cancelAndJoin()
                    assertEquals(1, accepted.get(), "the one link the test is about")
                }
            }
        }

    private suspend fun ConnectionScope.listening(offered: List<ApplicationProtocol>) =
        bindTcp(
            BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
            config = config,
            tls = TlsServerConfig.of(identity()).withApplicationProtocols(offered),
        ).fold({ it }, { error("$it") })

    /**
     * The client's own tasks run as they come; every connection's pump (a one-at-a-time view of this, [pumpOf]) is held until [release],
     * so a test decides what happens before a connection's pump first runs.
     */
    private class HeldPumps : CoroutineDispatcher() {
        private val held = ConcurrentLinkedQueue<Pair<CoroutineContext, Runnable>>()
        private val released = AtomicBoolean(false)
        val firstHeld = CompletableDeferred<Unit>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = Dispatchers.Default.dispatch(context, block)

        override fun limitedParallelism(
            parallelism: Int,
            name: String?,
        ): CoroutineDispatcher = Pump(Dispatchers.Default.limitedParallelism(parallelism, name))

        fun release() {
            released.set(true)
            drain()
        }

        private fun drain() {
            while (true) {
                val (context, block) = held.poll() ?: return
                Dispatchers.Default.dispatch(context, block)
            }
        }

        private inner class Pump(
            private val turns: CoroutineDispatcher,
        ) : CoroutineDispatcher() {
            override fun dispatch(
                context: CoroutineContext,
                block: Runnable,
            ) {
                held.add(context to Runnable { turns.dispatch(context, block) })
                firstHeld.complete(Unit)
                if (released.get()) drain()
            }
        }
    }

    @Test
    fun aCertificateNobodyTrustsIsNotSent() =
        runBlocking {
            connectionScope(config) {
                val server =
                    bindHttp2(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), TlsServerConfig.of(identity()))
                        .servedBy {
                            respond(ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty))
                        }.fold({ it }, { error("$it") })
                val origin = Origin.Https("127.0.0.1", server.port.number)
                val url = Url.Https(origin, RequestTarget("/x"))
                assertIs<Untrusted>(
                    assertIs<RequestNotSent.NoConnection>(assertIs<HttpResult.NotSent>(httpClient().get(url, Bodies.Text)).why).why,
                )
                // The same server, trusted for this one origin.
                httpClient(HttpSettings.Default.withTls(origin, TlsConfig.Insecure)).get(url, Bodies.Text).success().let { }
            }
        }

    private suspend fun HttpResponse.text(): String {
        val text = StringBuilder()
        body.readEach { text.append(readString()) }.let { }
        return text.toString()
    }

    internal companion object {
        private val store: ByteArray by lazy {
            val dir =
                kotlin.io.path
                    .createTempDirectory("client-tls")
                    .toFile()
            try {
                val file = File(dir, "k.p12")
                val made =
                    ProcessBuilder(
                        listOf(File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "s", "-keyalg", "EC") +
                            listOf("-groupname", "secp256r1", "-dname", "CN=localhost", "-ext", "san=dns:localhost,ip:127.0.0.1") +
                            listOf("-storetype", "PKCS12", "-storepass", "secret", "-keypass", "secret", "-keystore", file.path),
                    ).redirectErrorStream(true).start()
                val said = made.inputStream.bufferedReader().readText()
                check(made.waitFor() == 0) { said }
                file.readBytes()
            } finally {
                dir.deleteRecursively()
            }
        }

        /** A self-signed certificate for loopback, made by the JDK's `keytool` for this run. */
        fun identity(): TlsIdentity {
            val bytes = BufferFactory.managed().allocate(store.size.bytes)
            bytes.writeBytes(store, 0, store.size)
            bytes.resetForRead()
            return TlsIdentity.Pkcs12(bytes, "secret".toCharArray())
        }
    }
}
