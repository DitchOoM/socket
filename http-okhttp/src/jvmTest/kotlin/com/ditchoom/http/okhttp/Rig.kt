@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.okhttp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.httpClient
import com.ditchoom.http.h2.server.Http2ServerExchange
import com.ditchoom.http.h2.server.bindHttp2
import com.ditchoom.http.server.HttpListener
import com.ditchoom.http.server.servedBy
import com.ditchoom.http.valueText
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.ServerTls
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.util.concurrent.CopyOnWriteArrayList

/** What one of our test servers saw of a request: what the app sent, as the wire carried it. */
class Served(
    val method: String,
    val target: String,
    val fields: List<Pair<String, String>>,
    val body: String,
    val bodyBytes: Long,
) {
    fun field(name: String): String? = fields.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    /** The fields every client may add or leave out as it likes: what the library or OkHttp says of itself. */
    fun comparable(): List<Pair<String, String>> = fields.filterNot { it.first in setOf("user-agent", "accept-encoding") }
}

/** A response head for a handler to answer with: [fields] in order. */
fun head(
    status: Int,
    vararg fields: Pair<String, String>,
): ResponseHead {
    val list = FieldList(BufferFactory.managed())
    for ((name, value) in fields) list.add(FieldName(name), value)
    return ResponseHead(Status(status), HttpVersion.Http2, list)
}

fun Fields.pairs(): List<Pair<String, String>> = (0 until size).map { name(it).text to valueText(it) }

/**
 * One of this library's own test servers, HTTP/2 over plain TCP (prior knowledge) on loopback, with two OkHttp clients that talk to it: a
 * plain one, and the same one sent through our HTTP client by [over]. A test makes the same call through both and compares what its app sees.
 */
class Rig(
    private val settings: HttpSettings = HttpSettings.Default,
    /** Called for each piece of a request's content as it arrives, before the handler runs. */
    private val onPiece: (Long) -> Unit = {},
    /** False: the handler reads the request's content itself, while it answers. */
    private val readsBody: Boolean = true,
    handler: suspend Http2ServerExchange.(Served) -> Responded,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val owner = ConnectionScope(scope, TransportConfig.Default)
    val served = CopyOnWriteArrayList<Served>()
    private val server: HttpListener<Http2ServerExchange> =
        runBlocking {
            owner
                .bindHttp2(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), ServerTls.Plaintext)
                .servedBy {
                    val text = StringBuilder()
                    var count = 0L
                    val type =
                        request.head.fields
                            .pairs()
                            .firstOrNull {
                                it.first.equals(
                                    "content-type",
                                    ignoreCase = true,
                                )
                            }?.second
                            .orEmpty()
                    val readable = "text" in type || "json" in type
                    if (readsBody) {
                        request.body.readEach {
                            count += remaining
                            onPiece(count)
                            if (readable && count <= SMALL) text.append(readString()) else skip()
                        }
                    }
                    val seen =
                        Served(
                            request.head.method.token,
                            request.head.target.text,
                            request.head.fields.pairs(),
                            text.toString(),
                            count,
                        )
                    served.add(seen)
                    handler(seen)
                }.fold({ it }, { error("no server: $it") })
        }
    val http: HttpClient = owner.httpClient(settings)
    val port: Int get() = server.port.number

    /** OkHttp as it is, talking HTTP/2 without TLS. */
    val plain: OkHttpClient = OkHttpClient.Builder().protocols(listOf(Protocol.H2_PRIOR_KNOWLEDGE)).build()

    /** The same client, its calls sent through [http]. */
    val adapted: OkHttpClient = plain.over(http)

    fun url(path: String = "/"): String = "http://127.0.0.1:$port$path"

    override fun close() {
        runBlocking { owner.shutdown() }
        scope.cancel()
    }

    private companion object {
        /** The most of a request's content a handler keeps as text. */
        const val SMALL = 1L shl 20
    }
}

/** Answers with [text]. */
suspend fun Http2ServerExchange.text(
    text: String,
    status: Int = 200,
    vararg fields: Pair<String, String>,
): Responded = respond(head(status, "content-type" to "text/plain; charset=utf-8", *fields)) { write { writeText(text) }.let { } }
