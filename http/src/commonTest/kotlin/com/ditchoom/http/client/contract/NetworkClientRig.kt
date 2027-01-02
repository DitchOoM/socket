@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.client.contract

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.get
import com.ditchoom.http.client.httpClientOn
import com.ditchoom.http.h2.server.serveHttp2
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.serving.Http2ServerOptions
import com.ditchoom.http.serving.onTcp
import com.ditchoom.http.serving.withDispatcher
import com.ditchoom.http.testkit.client.CallRun
import com.ditchoom.http.testkit.client.CallScript
import com.ditchoom.http.testkit.client.EarlyAnswerRun
import com.ditchoom.http.testkit.client.EarlyAnswerScript
import com.ditchoom.http.testkit.client.HttpClientRig
import com.ditchoom.http.testkit.client.InterimsHeard
import com.ditchoom.http.testkit.client.ResponseEnd
import com.ditchoom.io.ByteIn
import com.ditchoom.io.keptMemory
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.MemoryByteOut
import com.ditchoom.io.testkit.contract.ByteOutContract
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.tcp.Reach
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Where a row's client and server meet: the test's network, or the platform's loopback. */
internal sealed interface ScriptNet {
    val config: TransportConfig
    val reach: Reach

    /** Where this library's server runs: a simulated network's in the test's time, never on threads of its own. */
    val server: Http2ServerOptions

    /** Serves every connection with [answer] until [scope] ends, and says where. */
    suspend fun serve(
        scope: CoroutineScope,
        owner: ConnectionScope,
        answer: suspend TcpConnection.() -> Unit,
    ): Origin.Http

    class Fake(
        test: TestScope,
    ) : ScriptNet {
        private val net = FakeNetwork(test)
        override val config: TransportConfig = net.config().leaked()
        override val reach: Reach = Reach.Through(net)

        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        override val server: Http2ServerOptions =
            kotlinx.coroutines.test.StandardTestDispatcher(test.testScheduler).let {
                HttpServerOptions.Default.withDispatcher(it)
            }

        override suspend fun serve(
            scope: CoroutineScope,
            owner: ConnectionScope,
            answer: suspend TcpConnection.() -> Unit,
        ): Origin.Http {
            net.host("script.test") {
                launch { net.bindTcp(BindTo.anyAddress(Port(8080)), ServerTls.Plaintext, config = config) { serve { answer() } }.let { } }
            }
            return Origin.Http("script.test", 8080)
        }
    }

    object Loopback : ScriptNet {
        override val config: TransportConfig get() = TransportConfig.Default.leaked()
        override val reach: Reach get() = Reach.Os
        override val server: Http2ServerOptions get() = HttpServerOptions.Default.onTcp()

        override suspend fun serve(
            scope: CoroutineScope,
            owner: ConnectionScope,
            answer: suspend TcpConnection.() -> Unit,
        ): Origin.Http {
            val listener =
                owner
                    .bindTcp(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), ServerTls.Plaintext, config = owner.config)
                    .fold({ it }, { error("no server: $it") })
            scope.launch { listener.serve { answer() } }
            return Origin.Http("127.0.0.1", listener.port.number)
        }
    }
}

/**
 * The public client and a server with a script, over whole connections. HTTP/1.1 is a server of bytes; HTTP/2 is this library's own, with
 * prior knowledge. A buffer that is not given back fails the test itself (the leak kit watches the config's memory).
 */
internal class NetworkClientRig(
    override val version: HttpVersion,
    private val net: ScriptNet,
) : HttpClientRig {
    override val interims: InterimsHeard get() = InterimsHeard.None

    override suspend fun run(script: EarlyAnswerScript): EarlyAnswerRun =
        throw UnsupportedOperationException("these rows need the link's room: ScriptedClientRig")

    override suspend fun call(script: CallScript): CallRun {
        val got = CompletableDeferred<String>()
        val headHeard = CompletableDeferred<Unit>()
        return withClient(script, got, headHeard = headHeard) { http, url ->
            val side = ClientSide(http, headHeard)
            val result = side.call(url, script)
            if (result is HttpResult.NotSent) error("not sent: ${result.why}")
            side.run(result, got.await(), buffersOut = 0)
        }
    }

    /**
     * Sends what [write] writes as the content of a request; the server must have it as [write] says, every byte once. The server answers
     * once [write] is done: an answer ends the call, and with it a writer that has sent its last byte and still looks for the end of its source.
     */
    suspend fun sendingContent(write: suspend ByteOutContract.() -> String) {
        // The same writes into memory say how long the content is, which HTTP/1.1 tells the server first.
        val expected = ByteOutContract(MemoryByteOut()).write()
        val got = CompletableDeferred<String>()
        val sent = CompletableDeferred<Result<String>>()
        withClient(CallScript(upload = expected, body = listOf("ok")), got, answersAfter = sent) { http, url ->
            val content =
                HttpContent.streamed("text/plain", TransferTotal.Known(expected.length.bytes)) {
                    sent.complete(runCatching { ByteOutContract(this).write() })
                }
            val answer = http.send(HttpRequest.of(Method.Post, url).withContent(content)) { }
            assertEquals(expected, sent.await().getOrThrow())
            assertIs<HttpResult.Success<Unit>>(answer)
        }
        assertEquals(expected.length, got.await().length, "bytes the server has")
        assertEquals(expected, got.await())
    }

    /** What [read] makes of the body of the answer [script] says, where the app's block reads it. */
    suspend fun <R> lendingBody(
        script: CallScript,
        read: suspend ByteIn.() -> R,
    ): R =
        withClient(script, CompletableDeferred()) { http, url ->
            when (val answer = http.get(url) { body.read() }) {
                is HttpResult.Success -> answer.value
                else -> error("$answer")
            }
        }

    private suspend fun <R> withClient(
        script: CallScript,
        got: CompletableDeferred<String>,
        answersAfter: Job = Job().apply { complete() },
        headHeard: CompletableDeferred<Unit> = CompletableDeferred(Unit),
        use: suspend (HttpClient, Url) -> R,
    ): R =
        connectionScope(net.config) {
            val owner = this
            coroutineScope {
                val serving = Job(coroutineContext[Job])
                val at =
                    net.serve(CoroutineScope(coroutineContext + serving), owner) {
                        if (version ==
                            HttpVersion.Http2
                        ) {
                            answerHttp2(owner, script, got, answersAfter, headHeard)
                        } else {
                            answerHttp11(script, got, answersAfter, headHeard)
                        }
                    }
                val http: HttpClient = owner.httpClientOn(HttpSettings.Default.withVersions(Versions.Only(version)), net.reach)
                val used = use(http, Url.Http(at, RequestTarget("/up")))
                http.shutdown(Shutdown.Graceful()).let { }
                serving.cancel()
                used
            }
        }

    private suspend fun TcpConnection.say(text: String) = write { writeText(text) }.let { }

    private suspend fun TcpConnection.answerHttp11(
        script: CallScript,
        got: CompletableDeferred<String>,
        answersAfter: Job,
        headHeard: CompletableDeferred<Unit>,
    ) {
        var request = ""
        readEach {
            request += readString()
            val end = request.indexOf("\r\n\r\n")
            if (got.isCompleted || end < 0 || request.length < end + 4 + script.upload.length) return@readEach
            got.complete(request.substring(end + 4))
            answersAfter.join()
            for (code in script.interim) say("HTTP/1.1 $code X\r\n\r\n")
            val chunked = script.trailers.isNotEmpty()
            say(
                "HTTP/1.1 ${script.status} X\r\n" +
                    if (chunked) "transfer-encoding: chunked\r\n\r\n" else "content-length: ${script.body.sumOf { it.length }}\r\n\r\n",
            )
            for ((i, piece) in script.body.withIndex()) {
                if (script.end == ResponseEnd.CutMidBody && i == script.body.lastIndex) {
                    say(piece.take(1))
                    // A reset makes the receiving system drop what the reader has not taken (macOS, Windows): the cut waits for the head to be heard.
                    headHeard.await()
                    this@answerHttp11.abort()
                    return@readEach
                }
                say(if (chunked) "${piece.length.toString(16)}\r\n$piece\r\n" else piece)
            }
            if (chunked) say("0\r\n" + script.trailers.joinToString("") { "${it.first}: ${it.second}\r\n" } + "\r\n")
        }.let { }
    }

    private class Cut : RuntimeException()

    private suspend fun TcpConnection.answerHttp2(
        owner: ConnectionScope,
        script: CallScript,
        got: CompletableDeferred<String>,
        answersAfter: Job,
        headHeard: CompletableDeferred<Unit>,
    ) {
        owner
            .serveHttp2(transport(net.config), net.server) {
                val text = StringBuilder()
                request.body.readEach { text.append(readString()) }.let { }
                got.complete(text.toString())
                answersAfter.join()
                for (code in script.interim) interim(ResponseHead(Status(code), HttpVersion.Http2, Fields.Empty)).let { }
                respond(ResponseHead(Status(script.status), HttpVersion.Http2, Fields.Empty)) {
                    for ((i, piece) in script.body.withIndex()) {
                        if (script.end == ResponseEnd.CutMidBody && i == script.body.lastIndex) {
                            write { writeText(piece.take(1)) }.let { }
                            headHeard.await()
                            throw Cut()
                        }
                        write { writeText(piece) }.let { }
                    }
                    val fields = FieldList(keptMemory())
                    for ((name, value) in script.trailers) fields.add(FieldName(name), value)
                    if (script.trailers.isNotEmpty()) closeWrite(fields).let { }
                }
            }.let { }
    }
}
