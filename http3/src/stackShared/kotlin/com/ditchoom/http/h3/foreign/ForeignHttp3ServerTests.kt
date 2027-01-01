@file:OptIn(
    ExperimentalHttpApi::class,
    ExperimentalIoApi::class,
    InternalHttpApi::class,
    InternalSocketApi::class,
    InternalQuicApi::class,
)

package com.ditchoom.http.h3.foreign

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Trailers
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpAnswered
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.get
import com.ditchoom.http.client.head
import com.ditchoom.http.client.httpClient
import com.ditchoom.http.client.post
import com.ditchoom.http.h3.client.Http3Connector
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.readEach
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.nothingHoldsUdpPort
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.reflect.KClass
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The one public HTTP client, `Versions.Only(Http3)` and `Versions.Http3First`, against an HTTP/3 server somebody else wrote: the QUIC and
 * HTTP/3 of the client and of the server share no code, so a bug symmetric across our own client and server (the loopback suites) shows
 * here. The server answers the paths `http3/docker-interop/server.py` documents: `/status/<code>`, `/big/<n>`, `/upload`, `/redirect`,
 * `/trailers`, `/goaway`, HEAD, and an echo of `x-*` request fields on anything else.
 *
 * A server that is not running skips visibly (a recorded skip naming the server). A lane that promised every test
 * (`SOCKET_REQUIRE_ALL_TESTS=1`, which `build-linux.yaml` sets) turns that skip into a failure: the lane starts both servers, so there nothing
 * may skip. Every failure after the first answer is a regression.
 */
abstract class ForeignHttp3ServerTests(
    private val family: String,
    private val host: String,
    private val port: Int,
    private val owner: KClass<*>,
    /** Where `/goaway` is asked: a server whose GOAWAY does not end other tests' connections (aioquic's is per connection). */
    private val goawayPort: Int = port,
) {
    private val origin get() = "https://$host:$port"

    private fun settings(versions: Versions): HttpSettings =
        HttpSettings.Default.withVersions(versions).withTls(com.ditchoom.tcp.TlsConfig.Insecure)

    private suspend fun <R> client(
        versions: Versions = Versions.Only(com.ditchoom.http.HttpVersion.Http3),
        block: suspend (HttpClient) -> R,
    ): R =
        connectionScope(TransportConfig.Default.leaked().withConnectTimeout(10.seconds)) {
            val scope: ConnectionScope = this
            val options = QuicClientOptions.Default.withCertificateCheck(CertificateCheck.Skipped)
            val http = scope.httpClient(settings(versions).withConnector(Http3Connector(scope, Quiche, options)))
            try {
                block(http)
            } finally {
                http.shutdown(Shutdown.Graceful()).let { }
            }
        }

    /**
     * Runs [body] against the server, or records a skip when nothing answers (the first call is the probe). A server that did not answer
     * is asked once a process, since each ask waits out the dial's bound: the tests after it record their own skip with that answer.
     * A lane that promised every test never gets that far: [recordSkip] fails there, so each of its tests asks for itself.
     */
    private fun foreign(
        versions: Versions = Versions.Only(com.ditchoom.http.HttpVersion.Http3),
        body: suspend (HttpClient) -> Unit,
    ) = recordedTest(timeout = 120.seconds) {
        val silent = SilentServers.whyOf(origin)
        if (silent != null) {
            recordSkip(owner, notRunning(silent))
            return@recordedTest
        }
        if (nothingHoldsUdpPort(port)) {
            recordSkip(owner, notRunning("no socket holds UDP $port"))
            return@recordedTest
        }
        withContext(Dispatchers.Default) {
            client(versions) { http ->
                val probe = http.get("$origin/status/204", Bodies.Discard)
                if (probe is HttpResult.NotSent) {
                    recordSkip(owner, notRunning("${probe.why}"))
                    SilentServers.add(origin, "${probe.why}")
                } else {
                    body(http)
                }
            }
        }
    }

    private fun notRunning(why: String) = SkipReason.ServerNotRunning("$family at $host:$port did not answer ($why); the lane starts it")

    /** Where the blackhole is (HTTP/2 over TLS on TCP, a UDP socket that never answers, one port number), when the server has one. */
    protected suspend fun blackhole(
        blackholePort: Int,
        body: suspend (HttpClient) -> Unit,
    ) = withContext(Dispatchers.Default) {
        if (nothingHoldsUdpPort(blackholePort)) {
            recordSkip(
                owner,
                SkipReason.ServerNotRunning(
                    "$family blackhole at $host:$blackholePort: no socket holds UDP $blackholePort; the lane starts it",
                ),
            )
            return@withContext
        }
        client(Versions.Http3First) { http ->
            val probe = http.get("https://$host:$blackholePort/probe", Bodies.Text)
            if (probe is HttpResult.NotSent) {
                recordSkip(
                    owner,
                    SkipReason.ServerNotRunning(
                        "$family blackhole at $host:$blackholePort did not answer (${probe.why}); the lane starts it",
                    ),
                )
            } else {
                body(http)
            }
        }
    }

    private fun HttpResult<*>.status(): Int = assertIs<HttpAnswered>(this, "$this").status.code

    protected fun getsAnswerAndBody() =
        foreign { http ->
            val got = http.get("$origin/anything", Bodies.Text)
            assertEquals("ok", assertIs<HttpResult.Success<String>>(got, "$got").value)
        }

    protected fun aLargeDownloadArrivesWhole() =
        foreign { http ->
            val size = 8L * 1024 * 1024
            var counted = 0L
            val got =
                http.get("$origin/big/$size") {
                    val end =
                        body.readEach {
                            counted += remaining
                            skip()
                        }
                    assertEquals<Any>(End.PeerFinished, end, "the content was cut after $counted bytes")
                    counted
                }
            assertEquals(size, assertIs<HttpResult.Success<Long>>(got, "$got").value)
        }

    /** A download that its block does not read yet holds up no other call, and comes whole once it is read. */
    protected fun aDownloadThatWaitsForItsReaderHoldsNobodyUp() =
        foreign { http ->
            val size = 8L * 1024 * 1024
            var counted = 0L
            val got =
                http.get("$origin/big/$size") {
                    repeat(20) { assertEquals("ok", assertIs<HttpResult.Success<String>>(http.get("$origin/anything", Bodies.Text)).value) }
                    assertEquals(204, http.get("$origin/status/204", Bodies.Discard).status())
                    val end =
                        body.readEach {
                            counted += remaining
                            skip()
                        }
                    assertEquals<Any>(End.PeerFinished, end, "the content was cut after $counted bytes")
                    counted
                }
            assertEquals(size, assertIs<HttpResult.Success<Long>>(got, "$got").value)
        }

    protected fun anUploadArrivesWhole() =
        foreign { http ->
            val size = 2 * 1024 * 1024
            val data = BufferFactory.managed().allocate(size.bytes)
            repeat(size) { data.writeByte((it % 251).toByte()) }
            data.resetForRead()
            val got = http.post("$origin/upload", HttpContent.of(Bodies.OctetStream, data), Bodies.Text)
            assertEquals("received $size", assertIs<HttpResult.Success<String>>(got, "$got").value)
        }

    protected fun aHeadHasTheHeadersAndNoBody() =
        foreign { http ->
            val got = http.head("$origin/anything") { head.status.code }
            assertEquals(200, assertIs<HttpResult.Success<Int>>(got, "$got").value)
        }

    protected fun a404IsItsOwnAnswerNotAFailure() =
        foreign { http ->
            val got = http.get("$origin/status/404", Bodies.Text)
            assertEquals(404, got.status())
        }

    protected fun aRedirectIsFollowed() =
        foreign { http ->
            val got = http.get("$origin/redirect", Bodies.Text)
            assertEquals("arrived", assertIs<HttpResult.Success<String>>(got, "$got").value)
        }

    protected fun trailersArrive() =
        foreign { http ->
            val got =
                http.get("$origin/trailers") {
                    body.readEach { }
                    trailers()
                }
            val trailers = assertIs<Trailers.Received>(assertIs<HttpResult.Success<Trailers>>(got, "$got").value)
            assertTrue(trailers.fields.size > 0, "the server's trailing field section is empty")
        }

    protected fun twoHundredRequestsShareOneConnection() =
        foreign { http ->
            repeat(200) {
                val got = http.get("$origin/item-$it", Bodies.Text)
                assertEquals("ok", assertIs<HttpResult.Success<String>>(got, "request $it: $got").value)
            }
        }

    protected fun aGoawayEndsTheConnectionForNewCallsAndTheNextOneDialsAgain() =
        foreign { http ->
            val first = http.get("https://$host:$goawayPort/goaway", Bodies.Text)
            assertEquals("bye", assertIs<HttpResult.Success<String>>(first, "$first").value)
            // The server said nothing above the first request is processed: the next call goes over a connection of its own.
            val next = http.get("https://$host:$goawayPort/after-goaway", Bodies.Text)
            assertEquals("ok", assertIs<HttpResult.Success<String>>(next, "$next").value)
        }

    protected fun http3FirstIsAnsweredOverQuic() =
        foreign(Versions.Http3First) { http ->
            val got = http.get("$origin/anything", Bodies.Text)
            assertEquals("ok", assertIs<HttpResult.Success<String>>(got, "$got").value)
        }

    /**
     * A network that swallows QUIC: UDP datagrams are read and never answered, TCP answers HTTP/2. `Http3First` answers over HTTP/2, asks
     * QUIC once, and for the next minute asks it no more (the server counts the datagrams it read).
     */
    protected fun http3FirstFallsBackToHttp2AndRemembers(blackholePort: Int) =
        recordedTest(timeout = 120.seconds) {
            blackhole(blackholePort) { http ->
                val origin = "https://$host:$blackholePort"
                val asked = http.get("$origin/after", Bodies.Text)
                assertEquals("over HTTP/2.0", assertIs<HttpResult.Success<String>>(asked, "$asked").value)
                val tried = assertIs<HttpResult.Success<String>>(http.get("$origin/udp-count", Bodies.Text)).value.toInt()
                assertTrue(tried >= 1, "QUIC was tried first: the server's UDP socket read $tried datagrams")
                val again = http.get("$origin/again", Bodies.Text)
                assertEquals("over HTTP/2.0", assertIs<HttpResult.Success<String>>(again, "$again").value)
                val after = assertIs<HttpResult.Success<String>>(http.get("$origin/udp-count", Bodies.Text)).value.toInt()
                assertEquals(tried, after, "the origin is remembered: QUIC was not tried again")
            }
        }
}

/** The servers that did not answer their first ask in this process, by origin, with why. Tests of one process run one after another. */
private object SilentServers {
    private val why = HashMap<String, String>()

    fun whyOf(origin: String): String? = why[origin]

    fun add(
        origin: String,
        reason: String,
    ) {
        why[origin] = reason
    }
}
