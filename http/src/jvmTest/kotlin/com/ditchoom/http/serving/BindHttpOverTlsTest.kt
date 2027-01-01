package com.ditchoom.http.serving

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Responded
import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.http.Versions
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.ClientOverTlsTest
import com.ditchoom.http.client.Http1Alpn
import com.ditchoom.http.client.Http2Alpn
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.get
import com.ditchoom.http.client.httpClient
import com.ditchoom.http.client.success
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.http.server.servedBy
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.NoCommonProtocol
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.ProtocolNegotiation
import com.ditchoom.transport.tls.Tls
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** `bindHttp` over TLS: ALPN says the version. With this library's clients, and with curl where the machine has one, over loopback. */
class BindHttpOverTlsTest {
    private suspend fun ServerExchange.answer(): Responded =
        respond(Status.Ok, Fields.Empty) { write { writeText("over ${request.head.version}") }.fold({}, { fail("$it") }) }

    /** [block] with the port of a server; its config lists a protocol of the app's own, which counts for nothing. */
    private fun served(
        tls: ServerTls = TlsServerConfig.of(ClientOverTlsTest.identity()).withApplicationProtocols(ApplicationProtocol("other")),
        block: suspend ConnectionScope.(Int) -> Unit,
    ) = runBlocking {
        withTimeout(60.seconds) {
            connectionScope {
                val server =
                    bindHttp(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), tls)
                        .servedBy { answer() }
                        .fold({ it }, { fail("not bound: $it") })
                block(server.port.number)
            }
        }
    }

    @Test
    fun aClientOfThisLibraryGetsTheVersionsItAsksFor() =
        served { port ->
            val url = Url.Https(Origin.Https("127.0.0.1", port), RequestTarget("/"))
            val settings = HttpSettings.Default.withTls(TlsConfig.Insecure)
            assertEquals("over HTTP/2", httpClient(settings).get(url, Bodies.Text).success(), "the server prefers it")
            assertEquals(
                "over HTTP/1.1",
                httpClient(settings.withVersions(Versions.Only(HttpVersion.Http11))).get(url, Bodies.Text).success(),
            )
        }

    /** Each offer, what is agreed, and that every one but h2 is answered in HTTP/1.1. */
    @Test
    fun theOfferOfAClientSaysItsVersion() =
        served { port ->
            val agreements =
                listOf(
                    emptyList<ApplicationProtocol>() to ProtocolNegotiation.NotOffered,
                    listOf(Http1Alpn) to ProtocolNegotiation.Agreed(Http1Alpn),
                    listOf(Http1Alpn, Http2Alpn) to ProtocolNegotiation.Agreed(Http2Alpn),
                    listOf(ApplicationProtocol("other"), Http1Alpn) to ProtocolNegotiation.Agreed(Http1Alpn),
                )
            for ((offer, agreed) in agreements) {
                connectTcp(Dial("127.0.0.1", port), TlsConfig.Insecure.withApplicationProtocols(offer)) {
                    assertEquals(agreed, assertIs<Tls.Negotiated>(tls).alpn, "$offer")
                    if (agreed != ProtocolNegotiation.Agreed(Http2Alpn)) {
                        write { writeText("GET / HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n") }.fold({}, { fail("$it") })
                        val text = StringBuilder()
                        assertEquals(End.PeerFinished, readEach { text.append(readString()) }, "$offer")
                        assertTrue("over HTTP/1.1" in text, "$offer: $text")
                    }
                }.fold({}, { fail("$offer: $it") })
            }
        }

    /** RFC 7301 section 3.2: no_application_protocol. */
    @Test
    fun aClientThatOffersOnlyOtherProtocolsIsRefusedInTheHandshake() =
        served { port ->
            val offer = listOf(ApplicationProtocol("other"))
            val why =
                connectTcp(
                    Dial("127.0.0.1", port),
                    TlsConfig.Insecure.withApplicationProtocols(offer),
                ).fold({ fail("connected") }, { it })
            assertEquals(offer, assertIs<NoCommonProtocol>(why).offered)
        }

    private fun curl(vararg args: String): String {
        val process = ProcessBuilder("curl", "-sS", "-i", "-k", "--max-time", "20", *args).redirectErrorStream(true).start()
        process.outputStream.close()
        val text = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(30, TimeUnit.SECONDS)) process.destroy()
        return text
    }

    /** What the machine's curl says of itself, empty when there is none. */
    private fun version(): String =
        try {
            curl("--version")
        } catch (_: java.io.IOException) {
            ""
        }

    @Test
    fun curlIsServedHttp11() {
        assumeTrue("curl is not on the path", version().startsWith("curl"))
        served { port ->
            val heard = curl("--http1.1", "https://127.0.0.1:$port/")
            assertTrue(heard.startsWith("HTTP/1.1 200") && heard.endsWith("over HTTP/1.1"), heard)
        }
        served(ServerTls.Plaintext) { port ->
            for (version in listOfNotNull("--http1.1", "--http2".takeIf { "HTTP2" in version() })) {
                // In clear text curl's --http2 asks for the h2c upgrade, which RFC 9113 dropped: the server goes on in HTTP/1.1.
                val heard = curl(version, "http://127.0.0.1:$port/")
                assertTrue(heard.startsWith("HTTP/1.1 200") && heard.endsWith("over HTTP/1.1"), "$version: $heard")
            }
        }
    }

    @Test
    fun curlIsServedHttp2() {
        assumeTrue("curl is not on the path, or speaks no HTTP/2", "HTTP2" in version())
        served { port ->
            val heard = curl("--http2", "https://127.0.0.1:$port/")
            assertTrue(heard.startsWith("HTTP/2 200") && heard.endsWith("over HTTP/2"), heard)
        }
        served(ServerTls.Plaintext) { port ->
            val heard = curl("--http2-prior-knowledge", "http://127.0.0.1:$port/")
            assertTrue(heard.startsWith("HTTP/2 200") && heard.endsWith("over HTTP/2"), heard)
        }
    }
}
