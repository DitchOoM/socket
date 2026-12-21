@file:OptIn(
    ExperimentalJsExport::class,
    InternalSocketApi::class,
    ExperimentalHttpApi::class,
    HttpBindingApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.jsslice

import com.ditchoom.address.Dial
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpBindingApi
import com.ditchoom.http.client.Route
import com.ditchoom.http.client.http
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.transport
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlin.js.Promise

@JsExport
sealed class HttpResult {
    abstract val kind: String
}

@JsExport
class HttpBody internal constructor(
    val text: String,
) : HttpResult() {
    override val kind: String get() = "body"
}

@JsExport
class HttpFailed internal constructor(
    val failure: SliceFailure,
) : HttpResult() {
    override val kind: String get() = "failed"
}

/** One GET of [path] on [host]:[port], the content as text, or why not. */
@JsExport
fun httpGet(
    host: String,
    port: Int,
    path: String,
    tls: Boolean = false,
    signal: AbortSignalLike? = null,
): Promise<HttpResult> =
    cancellable(signal) {
        val clientTls: ClientTls = if (tls) TlsConfig.Default else ClientTls.Plaintext
        val origin = if (tls) Origin.Https(host, port) else Origin.Http(host, port)
        val client = processScope.http(TcpConnection.transport(Dial(host, port), TransportConfig.Default, clientTls), origin)
        try {
            val exchange = client.begin(Route(Method.Get, ReplaySafety.Safe))
            exchange.path(path)
            var out: HttpResult? = null
            exchange.read(Bodies.Text).fold({ out = HttpBody(it) }, { out = HttpFailed(it.slice()) })
            out!!
        } finally {
            client.shutdown()
        }
    }
