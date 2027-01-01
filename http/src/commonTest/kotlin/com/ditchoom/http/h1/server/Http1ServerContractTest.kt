@file:OptIn(ExperimentalSansIoApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.h1.server

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Trailers
import com.ditchoom.http.Url
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpFailed
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.HttpResponse
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.httpClientOn
import com.ditchoom.http.h1.H1ServerSettings
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.serving.ServerContractRows
import com.ditchoom.http.serving.VersionClient
import com.ditchoom.http.serving.VersionRig
import com.ditchoom.http.testkit.server.Heard
import com.ditchoom.http.testkit.server.ServerClient
import com.ditchoom.http.testkit.server.UnreadAnswer
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.tcp.Reach
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.test.fail

/** The server contract every HTTP version answers, run against the HTTP/1.1 server alone over loopback TCP and this library's own client. */
class Http1ServerContractTest :
    ServerContractRows(
        VersionRig(Http1Client) { handler ->
            val listener =
                bindTcp(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), ServerTls.Plaintext)
                    .fold({ it }, { fail("bind failed: $it") })
            val members = group(config)
            CoroutineScope(SupervisorJob()).launch {
                listener.serve {
                    members
                        .serveHttp1(
                            transport(config),
                            Http1ServedOptions(H1ServerSettings.Default, HttpServerOptions.Default, Dispatchers.Default),
                        ) {
                            handler()
                        }.let { }
                }
            }
            listener.port
        },
    )

internal object Http1Client : VersionClient {
    override val version: HttpVersion = HttpVersion.Http11

    /** HTTP/1.1 has no code to cut an exchange with: what stands for one is the status 500. */
    override val internalErrorCode: Long = 500
    override val cancelCode: Long get() = fail("HTTP/1.1 cancels by closing its connection, which has no code")

    override suspend fun on(
        owner: ConnectionScope,
        port: Port,
        length: (String?) -> Unit,
    ): ServerClient =
        Client(
            owner.httpClientOn(HttpSettings.Default.withVersions(Versions.Only(HttpVersion.Http11)), Reach.Os),
            Origin.Http("127.0.0.1", port.number),
            length,
        )

    private class Client(
        private val http: HttpClient,
        private val at: Origin.Http,
        private val length: (String?) -> Unit,
    ) : ServerClient {
        override suspend fun call(
            method: Method,
            path: String,
            body: String,
        ): Heard {
            val plain = HttpRequest.of(method, Url.Http(at, RequestTarget(path)))
            val request =
                if (body.isEmpty()) {
                    plain
                } else {
                    plain.withContent(
                        HttpContent.streamed("text/plain", TransferTotal.Known(body.length.bytes)) { write { writeText(body) }.let { } },
                    )
                }
            return heard(http.send(request) { read(this) })
        }

        override suspend fun <T> unread(
            path: String,
            block: suspend UnreadAnswer.() -> T,
        ): T {
            val result =
                http.send(HttpRequest.of(Method.Get, Url.Http(at, RequestTarget(path)))) {
                    val response = this
                    block(
                        object : UnreadAnswer {
                            override suspend fun read(): Heard = read(response)

                            override suspend fun reset() = fail("no code to give an answer up with")
                        },
                    )
                }
            return (result as? HttpResult.Success)?.value ?: fail("no head: $result")
        }

        private suspend fun read(response: HttpResponse): Heard {
            val text = StringBuilder()
            val end = response.body.readEach { text.append(readString()) }
            if (end != End.PeerFinished) return Heard.Cut(0)
            val trailers =
                (response.trailers() as? Trailers.Received)?.fields?.let { f ->
                    (0 until f.size).map { f.name(it).text.lowercase() to f.value(it).let { v -> v.readText(v.remaining()) } }
                }
            val fields = response.head.fields
            length(
                (0 until fields.size).firstOrNull { fields.name(it).text.equals("content-length", ignoreCase = true) }?.let {
                    fields.value(it).let { v -> v.readText(v.remaining()) }
                },
            )
            return Heard.Answer(response.head.status.code, text.toString(), trailers ?: emptyList())
        }

        private fun heard(result: HttpResult<Heard>): Heard =
            when (result) {
                is HttpResult.Success -> result.value
                is HttpFailed ->
                    if (result.status.code ==
                        500
                    ) {
                        Heard.Cut(500)
                    } else {
                        Heard.Answer(result.status.code, result.content.decodeToString())
                    }
                else -> Heard.Cut(0)
            }
    }
}
