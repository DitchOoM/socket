package com.ditchoom.http.client

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Unsupported
import com.ditchoom.http.Url
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.h2.server.Http2Security
import com.ditchoom.http.h2.server.bindHttp2
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.bindTcp
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The public client over real TLS on loopback: the server picks the version in the handshake, and the client speaks it. */
class ClientOverTlsTest {
    private val config = TransportConfig.Default.leaked()
    private val trusting = HttpSettings.Default.withTls(TlsConfig.Insecure)

    @Test
    fun aServerThatPicksH2IsSpokenToInHttp2AndItsCallsShareOneConnection() =
        runBlocking {
            connectionScope(config) {
                val connections = AtomicInteger()
                val server =
                    bindHttp2(Http2Security.Tls(TlsServerConfig.of(identity())), BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral)) {
                        connections.set(maxOf(connections.get(), stream.id))
                        respond(ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)) { write { writeText("over h2") }.let { } }
                    }.fold({ it }, { error("$it") })
                val http = httpClient(trusting)
                val url = Url.Https(Origin.Https("127.0.0.1", server.port.number), RequestTarget("/x"))
                val answers = coroutineScope { List(5) { async { http.get(url) { head.version to text() } } }.awaitAll() }
                for (answer in answers) assertEquals(HttpVersion.Http2 to "over h2", answer.success())
                // Five requests on one connection are its streams 1 to 9.
                assertEquals(9, connections.get())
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
                        assertIs<Unsupported>(assertIs<HttpResult.NotSent>(http.send(only2, Bodies.Text)).why)
                        http.shutdown().let { }
                        serving.cancelAndJoin()
                    }
                }
            }
        }

    @Test
    fun aCertificateNobodyTrustsIsNotSent() =
        runBlocking {
            connectionScope(config) {
                val server =
                    bindHttp2(Http2Security.Tls(TlsServerConfig.of(identity())), BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral)) {
                        respond(ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty))
                    }.fold({ it }, { error("$it") })
                val origin = Origin.Https("127.0.0.1", server.port.number)
                val url = Url.Https(origin, RequestTarget("/x"))
                assertIs<Untrusted>(assertIs<HttpResult.NotSent>(httpClient().get(url, Bodies.Text)).why)
                // The same server, trusted for this one origin.
                httpClient(HttpSettings.Default.withTls(origin, TlsConfig.Insecure)).get(url, Bodies.Text).success().let { }
            }
        }

    private suspend fun HttpResponse.text(): String {
        val text = StringBuilder()
        body.readEach { text.append(readString()) }.let { }
        return text.toString()
    }

    private companion object {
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
