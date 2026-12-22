@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.client.contract

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.http.Versions
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.httpClientOn
import com.ditchoom.http.h2.server.serveHttp2
import com.ditchoom.http.testkit.client.CallRun
import com.ditchoom.http.testkit.client.CallScript
import com.ditchoom.http.testkit.client.EarlyAnswerRun
import com.ditchoom.http.testkit.client.EarlyAnswerScript
import com.ditchoom.http.testkit.client.HttpClientRig
import com.ditchoom.http.testkit.client.InterimsHeard
import com.ditchoom.http.testkit.client.ResponseEnd
import com.ditchoom.io.keptMemory
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.Reach
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope

/** Where a row's client and server meet: the test's network, or the platform's loopback. */
internal sealed interface ScriptNet {
    val config: TransportConfig
    val reach: Reach

    /** Binds on this net and runs [listening] on the listener. */
    suspend fun <R> bound(
        owner: ConnectionScope,
        listening: suspend TcpListener.() -> R,
    ): Outcome<R>

    class Fake(
        test: TestScope,
    ) : ScriptNet {
        private val net = FakeNetwork(test)
        override val config: TransportConfig = net.config().leaked()
        override val reach: Reach = Reach.Through(net)

        override suspend fun <R> bound(
            owner: ConnectionScope,
            listening: suspend TcpListener.() -> R,
        ): Outcome<R> = net.bindTcp(BindTo.at(IpAddress("127.0.0.1"), LocalPort.At(Port(8080))), config) { listening() }
    }

    object Loopback : ScriptNet {
        override val config: TransportConfig get() = TransportConfig.Default.leaked()
        override val reach: Reach get() = Reach.Os

        override suspend fun <R> bound(
            owner: ConnectionScope,
            listening: suspend TcpListener.() -> R,
        ): Outcome<R> = owner.bindTcp(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), config = config) { listening() }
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
        return connectionScope(net.config) {
            val owner = this
            val http: HttpClient = httpClientOn(HttpSettings.Default.withVersions(Versions.Only(version)), net.reach)
            val answered =
                net.bound(owner) {
                    val listener = this
                    coroutineScope {
                        val serving =
                            launch {
                                listener.serve {
                                    if (version == HttpVersion.Http2) answerHttp2(owner, script, got) else answerHttp11(script, got)
                                }
                            }
                        val url = Url.Http(Origin.Http("127.0.0.1", listener.port.number), RequestTarget("/up"))
                        val side = ClientSide(http)
                        val result = side.call(url, script)
                        val run = side.run(result, got.await(), buffersOut = 0)
                        http.shutdown(Shutdown.Graceful()).let { }
                        serving.cancel()
                        run
                    }
                }
            answered.fold({ it }, { error("no server: $it") })
        }
    }

    private suspend fun TcpConnection.say(text: String) = write { writeText(text) }.let { }

    private suspend fun TcpConnection.answerHttp11(
        script: CallScript,
        got: CompletableDeferred<String>,
    ) {
        var request = ""
        readEach {
            request += readString()
            val end = request.indexOf("\r\n\r\n")
            if (got.isCompleted || end < 0 || request.length < end + 4 + script.upload.length) return@readEach
            got.complete(request.substring(end + 4))
            for (code in script.interim) say("HTTP/1.1 $code X\r\n\r\n")
            val chunked = script.trailers.isNotEmpty()
            say(
                "HTTP/1.1 ${script.status} X\r\n" +
                    if (chunked) "transfer-encoding: chunked\r\n\r\n" else "content-length: ${script.body.sumOf { it.length }}\r\n\r\n",
            )
            for ((i, piece) in script.body.withIndex()) {
                if (script.end == ResponseEnd.CutMidBody && i == script.body.lastIndex) {
                    say(piece.take(1))
                    this@answerHttp11.close()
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
    ) {
        owner
            .serveHttp2(transport(net.config)) {
                val text = StringBuilder()
                request.body.readEach { text.append(readString()) }.let { }
                got.complete(text.toString())
                for (code in script.interim) interim(ResponseHead(Status(code), HttpVersion.Http2, Fields.Empty)).let { }
                respond(ResponseHead(Status(script.status), HttpVersion.Http2, Fields.Empty)) {
                    for ((i, piece) in script.body.withIndex()) {
                        if (script.end == ResponseEnd.CutMidBody && i == script.body.lastIndex) {
                            write { writeText(piece.take(1)) }.let { }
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
