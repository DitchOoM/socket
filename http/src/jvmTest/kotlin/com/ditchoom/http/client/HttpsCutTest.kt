@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.EngineApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.client

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.http.Method
import com.ditchoom.io.ByteLink
import com.ditchoom.io.Deadline
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.Portion
import com.ditchoom.io.drive
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.connectTcp
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The [HttpOrigin] client over real TLS to a server that closes with close_notify and without: a response that only the close
 * ends succeeds only with it, one whose length is known either way, and a pooled connection closed while idle fails no call.
 */
class HttpsCutTest {
    private enum class Close { WithNotify, WithoutNotify }

    /** A connection's TLS side and the TCP socket under it, whose own close sends a FIN and no close_notify. */
    private class Accepted(
        private val tcp: Socket,
        private val tls: SSLSocket,
    ) {
        fun answer(text: String) {
            var tail = 0
            while (tail != 0x0D0A0D0A) tail = (tail shl 8) or tls.inputStream.read().also { check(it >= 0) { "no request" } }
            tls.outputStream.write(text.toByteArray())
            tls.outputStream.flush()
        }

        fun close(how: Close) =
            when (how) {
                Close.WithNotify -> tls.close()
                Close.WithoutNotify -> tcp.close()
            }
    }

    private val context = serverContext()
    private val origin = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val accepted = LinkedBlockingQueue<Accepted>()

    init {
        thread(isDaemon = true, name = "https-cut-accept") {
            try {
                while (true) {
                    val tcp = origin.accept()
                    val tls = context.socketFactory.createSocket(tcp, null, tcp.port, false) as SSLSocket
                    tls.useClientMode = false
                    accepted.put(Accepted(tcp, tls))
                }
            } catch (_: Exception) {
                // closed
            }
        }
    }

    @AfterTest
    fun close() = origin.close()

    private fun next(): Accepted = accepted.poll(10, TimeUnit.SECONDS) ?: error("no connection")

    private fun http(): HttpOrigin =
        httpForTest(
            TcpConnection.transport(Dial("127.0.0.1", origin.localPort), TlsConfig.Insecure, config = TransportConfig.Default.leaked()),
            com.ditchoom.http.Origin
                .Http("127.0.0.1", origin.localPort),
            BufferFactory.Default,
        )

    private suspend fun get(http: HttpOrigin): Outcome<String, Failure> {
        val ex = http.begin(Route(Method.Get, ReplaySafety.Safe))
        ex.path("/")
        return withTimeout(20.seconds) { BuiltRequest(ex).read(Bodies.Text) }
    }

    private fun calls(
        response: String,
        how: Close,
    ): Outcome<String, Failure> {
        val http = http()
        val serving =
            thread(isDaemon = true) {
                val c = next()
                c.answer(response)
                c.close(how)
            }
        return runBlocking {
            try {
                get(http)
            } finally {
                http.endNow()
                serving.join(10_000)
            }
        }
    }

    private fun Outcome<String, Failure>.ok() = fold({ it }, { error("failed: $it") })

    @Test
    fun aResponseWithNoLengthIsWholeOnlyWithCloseNotify() {
        val response = "HTTP/1.1 200 OK\r\nConnection: close\r\n\r\ncontent"
        assertEquals("content", calls(response, Close.WithNotify).ok())
        val cut = calls(response, Close.WithoutNotify).fold({ error("success with \"$it\"") }, { it })
        assertEquals(LossKind.EndUnconfirmed, assertIs<End.Lost>(cut.raw()).why)
    }

    @Test
    fun aResponseWhoseLengthIsKnownIsWholeEitherWay() {
        for (how in Close.entries) {
            for (connection in listOf("close", "keep-alive")) {
                assertEquals("content", calls("HTTP/1.1 200 OK\r\nConnection: $connection\r\nContent-Length: 7\r\n\r\ncontent", how).ok())
                val chunked = "HTTP/1.1 200 OK\r\nConnection: $connection\r\nTransfer-Encoding: chunked\r\n\r\n7\r\ncontent\r\n0\r\n\r\n"
                assertEquals("content", calls(chunked, how).ok())
            }
        }
    }

    @Test
    fun anIdleConnectionClosedEitherWayFailsNoLaterCall() =
        runBlocking {
            for (how in Close.entries) {
                val http = http()
                try {
                    // The call after finds the connection gone, or meets its end on the way out: both, over the rounds.
                    repeat(20) { round ->
                        val serving =
                            thread(isDaemon = true) {
                                val c = next()
                                c.answer("HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\n${round % 10}")
                                c.close(how)
                            }
                        assertEquals("${round % 10}", get(http).ok(), "round $round, $how")
                        if (round % 2 == 0) serving.join(10_000)
                    }
                } finally {
                    http.endNow()
                }
            }
        }

    /**
     * The one order the rounds above meet by chance: the TLS engine has opened the server's close_notify, so it refuses the next write, and the
     * pump, not yet told of the end, puts the next call on the connection.
     */
    @Test
    fun aCallThatMeetsTheServersCloseBeforeItsConnectionKnowsOfItGoesOnAFreshOne() =
        runBlocking {
            val transport = EndToldLate()
            val http =
                httpForTest(
                    transport,
                    com.ditchoom.http.Origin
                        .Http("127.0.0.1", origin.localPort),
                    BufferFactory.Default,
                )
            try {
                val serving =
                    thread(isDaemon = true) {
                        for (content in listOf("1", "2")) {
                            val c = next()
                            c.answer("HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\n$content")
                            c.close(Close.WithNotify)
                        }
                    }
                assertEquals("1", get(http).ok())
                withTimeout(20.seconds) { transport.endRead.await() }
                assertEquals("2", get(http).ok())
                transport.tell.complete(Unit)
                serving.join(10_000)
            } finally {
                transport.tell.complete(Unit)
                http.endNow()
            }
        }

    /** Real TLS connections whose peer's end is read, [endRead], and told to the pump only at [tell]. */
    private inner class EndToldLate : Transport {
        val endRead = CompletableDeferred<Unit>()
        val tell = CompletableDeferred<Unit>()
        private val config = TransportConfig.Default.leaked()
        private val owner = ConnectionScope(CoroutineScope(SupervisorJob()), config)

        override val clock: Clock get() = config.clocks.monotonic

        override val memory: BufferFactory get() = config.bufferFactory

        override suspend fun run(session: Driven): Failure {
            val dial = Dial("127.0.0.1", origin.localPort)
            val connection = owner.connectTcp(dial, tls = TlsConfig.Insecure).orReturn { return it }
            return drive(Link(connection), session, clock, Limits.Default, config.io.readBufferSize, memory)
        }

        private inner class Link(
            private val connection: TcpConnection,
        ) : ByteLink {
            override val info: LinkInfo get() = LinkInfo.ByteStream

            override suspend fun read(
                into: WriteBuffer,
                to: LinkReads,
            ) = connection.read(Deadline.UntilClosed) { readInto(into) }.fold({ to.bytes(it) }, { why ->
                if (why === End.PeerFinished) {
                    endRead.complete(Unit)
                    tell.await()
                    to.finished()
                } else {
                    to.ended(why.asEnd())
                }
            })

            override suspend fun write(
                portion: Portion,
                to: LinkWrites,
            ) = connection.scopedSends.write(portion, written = { to.written() }, failed = { to.ended(it.asEnd()) })

            override suspend fun finish(to: LinkWrites) = connection.closeWrite().fold({ to.written() }, { to.ended(it.asEnd()) })

            override fun stop(code: EndCode) = Unit

            override suspend fun abort(code: EndCode) = connection.abort()

            override suspend fun close() = connection.abort()
        }
    }

    private companion object {
        /** A self-signed certificate `keytool` makes: the client here trusts any. */
        fun serverContext(): SSLContext {
            val dir =
                kotlin.io.path
                    .createTempDirectory("https-cut")
                    .toFile()
            try {
                val store = File(dir, "k.p12")
                val keytool = File(System.getProperty("java.home"), "bin/keytool").path
                val made =
                    ProcessBuilder(
                        listOf(keytool, "-genkeypair", "-alias", "s", "-keyalg", "EC", "-dname", "CN=localhost", "-storetype", "PKCS12") +
                            listOf("-storepass", "secret", "-keypass", "secret", "-keystore", store.path),
                    ).redirectErrorStream(true).start()
                val said = made.inputStream.bufferedReader().readText()
                check(made.waitFor() == 0) { said }
                val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, "secret".toCharArray()) } }
                val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                managers.init(keys, "secret".toCharArray())
                return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
            } finally {
                dir.deleteRecursively()
            }
        }
    }
}
