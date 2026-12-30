@file:OptIn(
    ExperimentalJsExport::class,
    ExperimentalHttpApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.jsslice

import com.ditchoom.http.AnsweredNo
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Url
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.get
import com.ditchoom.http.client.httpClient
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
    signal: AbortSignal? = null,
): Promise<HttpResult> =
    cancellable(signal) {
        val target = RequestTarget(path)
        val client = processScope.httpClient()
        try {
            val answer = client.get(if (tls) Url.Https(Origin.Https(host, port), target) else Url.Http(Origin.Http(host, port), target), Bodies.Text)
            sliced(answer)
        } finally {
            client.shutdown()
        }
    }

private fun sliced(answer: com.ditchoom.http.api.HttpResult<String>): HttpResult =
    when (answer) {
        is com.ditchoom.http.api.HttpResult.Success -> HttpBody(answer.value)
        is com.ditchoom.http.api.HttpResult.NotSent -> HttpFailed(answer.why.slice())
        is com.ditchoom.http.api.HttpResult.NoResponse -> HttpFailed(answer.why.slice())
        is com.ditchoom.http.api.HttpResult.Incomplete -> HttpFailed(answer.why.slice())
        is com.ditchoom.http.api.HttpFailed -> HttpFailed(AnsweredNo(answer.status, answer.content).slice())
    }
