@file:OptIn(
    ExperimentalHttpApi::class,
    ExperimentalIoApi::class,
    InternalHttpApi::class,
    InternalIoApi::class,
    InternalSocketApi::class,
    EngineApi::class,
)

package com.ditchoom.benchmark.app

import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.httpClient
import com.ditchoom.http.client.send
import com.ditchoom.http.h2.server.bindHttp2
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.http.quic.withHttp3Only
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.FieldName
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.bindTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** The three ways a web request goes in this workload: the HTTP version, the one its server speaks and its client is told to use. */
internal enum class Web(
    val version: HttpVersion,
    val label: String,
) {
    Http11(HttpVersion.Http11, "HTTP/1.1"),
    Http2(HttpVersion.Http2, "HTTP/2"),
    Http3(HttpVersion.Http3, "HTTP/3"),
}

/**
 * What most apps do first: web requests over TLS. Three servers on loopback, in this process, each speaking one version (HTTP/1.1 and
 * HTTP/2 over TCP with TLS and their ALPN, HTTP/3 over QUIC), and the library's own client calling each: a GET, then a POST of a small
 * JSON-like body that is answered with a JSON-like body. Every call is awaited and checked (the status, the body that came back, and
 * that the server of that version saw it), and a call that is not as expected throws: the generation of the profile fails with it.
 */
internal class HttpWorkload(
    private val owner: ConnectionScope,
    /** A new identity of the benchmark certificate each time: one that was handed to a server is consumed. */
    private val identity: () -> TlsIdentity,
    private val quicTls: () -> QuicTlsConfig,
    quicOptions: QuicClientOptions,
    private val served: QuicServerOptions,
) {
    private val seen = Web.entries.associateWith { AtomicInteger() }

    /** One call set: the first GET of [web] alone (what a cold start through that version's first request measures), then [rounds] of more. */
    suspend fun run(
        web: Web,
        rounds: Int,
        firstDone: () -> Unit = {},
    ) = coroutineScope {
        val server = serve(web, this)
        val client = client(web)
        try {
            val url = Url.Https(Origin.Https("127.0.0.1", server.port), RequestTarget("/first"))
            get(client, web, url)
            firstDone()
            repeat(rounds) {
                get(client, web, Url.Https(Origin.Https("127.0.0.1", server.port), RequestTarget("/item/$it")))
                post(client, web, Url.Https(Origin.Https("127.0.0.1", server.port), RequestTarget("/items")), it)
            }
            check(seen.getValue(web).get() == 1 + 2 * rounds) {
                "${web.label}: the server saw ${seen.getValue(web).get()} of ${1 + 2 * rounds} requests"
            }
        } finally {
            client.shutdown()
            server.stop()
        }
    }

    /** All three, one after the other, [rounds] each. */
    suspend fun runAll(rounds: Int) {
        for (web in Web.entries) run(web, rounds)
    }

    /** Without a check of their own: the client's `withTls` says it for every version. */
    private val http3Options = quicOptions.withCertificateCheck(CertificateCheck.Required.Default)

    private fun client(web: Web): HttpClient {
        val settings = HttpSettings.Default.withTls(TlsConfig.Insecure)
        return owner.httpClient(if (web == Web.Http3) settings.withHttp3Only(Quiche, http3Options) else settings)
    }

    private suspend fun get(
        client: HttpClient,
        web: Web,
        url: Url,
    ) {
        val request = HttpRequest.of(Method.Get, url).withVersions(Versions.Only(web.version))
        val answer = client.send(request, Bodies.Text)
        val success = answer as? HttpResult.Success ?: error("${web.label} GET ${url.target}: $answer")
        check(success.status == Status.Ok) { "${web.label} GET ${url.target}: ${success.status}" }
        check(success.value == GET_ANSWER) { "${web.label} GET ${url.target}: answered ${success.value}" }
    }

    private suspend fun post(
        client: HttpClient,
        web: Web,
        url: Url,
        n: Int,
    ) {
        val body = jsonBody(n)
        val request =
            HttpRequest
                .of(Method.Post, url)
                .withVersions(Versions.Only(web.version))
                .withContent(HttpContent.of(Bodies.text(JSON), body))
        val answer = client.send(request, Bodies.Text)
        val success = answer as? HttpResult.Success ?: error("${web.label} POST ${url.target}: $answer")
        check(success.status == Status.Ok) { "${web.label} POST ${url.target}: ${success.status}" }
        check(success.value == postAnswer(body)) { "${web.label} POST ${url.target}: answered ${success.value}" }
    }

    private interface Serving {
        val port: Int

        suspend fun stop()
    }

    private suspend fun serve(
        web: Web,
        scope: CoroutineScope,
    ): Serving =
        when (web) {
            Web.Http11 -> serveHttp11(scope)
            Web.Http2 -> serveHttp2(scope)
            Web.Http3 -> serveHttp3(scope)
        }

    private suspend fun serveHttp2(scope: CoroutineScope): Serving {
        val server =
            owner
                .bindHttp2(BindTo.loopback(LocalPort.Ephemeral), TlsServerConfig.of(identity()))
                .orReturn { error("the HTTP/2 server was not bound: $it") }
        scope.launch { server.serve { answer(Web.Http2) } }
        return object : Serving {
            override val port: Int = server.port.number

            override suspend fun stop() = server.stopAccepting()
        }
    }

    private suspend fun serveHttp3(scope: CoroutineScope): Serving {
        val server =
            owner
                .bindHttp3(Quiche, BindTo.loopback(LocalPort.Ephemeral), quicTls(), quicOptions = served)
                .orReturn { error("the HTTP/3 server was not bound: $it") }
        scope.launch { server.serve { answer(Web.Http3) } }
        return object : Serving {
            override val port: Int = server.port.number

            override suspend fun stop() = server.stopAccepting()
        }
    }

    /** What a handler of HTTP/2 or HTTP/3 does: reads the request's content, counts it, answers JSON. */
    private suspend fun ServerExchange.answer(web: Web): Responded {
        val posted = StringBuilder()
        request.body.readEach { posted.append(readString()) }.let { }
        seen.getValue(web).incrementAndGet()
        val reply =
            if (request.head.method == Method.Post) postAnswer(posted.toString()) else GET_ANSWER
        val fields = FieldList(BufferFactory.Default)
        fields.add(FieldName("content-type"), JSON)
        return respond(ResponseHead(Status.Ok, web.version, fields), BufferFactory.Default.wrap(reply.encodeToByteArray()) as ReadBuffer)
    }

    /**
     * HTTP/1.1 is a TLS listener that offers `http/1.1` and answers the requests it reads by hand, as the library's own tests' servers
     * do: the client is the library's, and so are the framing and the TLS under it.
     */
    private suspend fun serveHttp11(scope: CoroutineScope): Serving {
        val listener =
            owner
                .bindTcp(
                    BindTo.loopback(LocalPort.Ephemeral),
                    tls = TlsServerConfig.of(identity()).withApplicationProtocols(listOf(ApplicationProtocol("http/1.1"))),
                ).orReturn { error("the HTTP/1.1 server was not bound: $it") }
        val serving = scope.launch { listener.serve { answerHttp11(this) } }
        return object : Serving {
            override val port: Int = listener.port.number

            override suspend fun stop() {
                listener.stopAccepting()
                serving.cancel()
            }
        }
    }

    private suspend fun answerHttp11(peer: TcpConnection) {
        val pending = StringBuilder()
        try {
            while (true) {
                var ended = false
                peer.read(Deadline.Within(TIMEOUT)) { pending.append(readString(remaining)) }.fold({ }, { ended = true })
                if (ended) break
                while (true) {
                    val request = takeRequest(pending) ?: break
                    seen.getValue(Web.Http11).incrementAndGet()
                    val reply = if (request.startsWith("POST ")) postAnswer(request.substringAfter("\r\n\r\n")) else GET_ANSWER
                    peer
                        .write {
                            writeText(
                                "HTTP/1.1 200 OK\r\ncontent-type: $JSON\r\ncontent-length: ${reply.encodeToByteArray().size}\r\n\r\n$reply",
                            )
                        }.orReturn { error("HTTP/1.1 answer not written: $it") }
                }
            }
        } finally {
            peer.close()
        }
    }

    /** The first whole request in [pending] (head and, for a POST, its content), removed from it; null while more bytes are owed. */
    private fun takeRequest(pending: StringBuilder): String? {
        val headEnd = pending.indexOf("\r\n\r\n")
        if (headEnd < 0) return null
        val head = pending.substring(0, headEnd)
        val length =
            head
                .lineSequence()
                .firstOrNull { it.startsWith("content-length:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                ?.toInt() ?: 0
        val total = headEnd + 4 + length
        if (pending.length < total) return null
        val request = pending.substring(0, total)
        pending.delete(0, total)
        return request
    }

    private companion object {
        val TIMEOUT = 10.seconds
        const val JSON = "application/json"
        const val GET_ANSWER = """{"hello":"socket","n":42,"ok":true}"""

        fun jsonBody(n: Int): String = """{"id":$n,"name":"socket","tags":["tcp","quic","http"],"nested":{"ok":true,"values":[1,2,3]}}"""

        fun postAnswer(body: String): String = """{"received":${body.length},"echo":$body}"""
    }
}
