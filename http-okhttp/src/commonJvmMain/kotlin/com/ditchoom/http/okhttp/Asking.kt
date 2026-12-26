package com.ditchoom.http.okhttp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Method
import com.ditchoom.http.Redirects
import com.ditchoom.http.client.FieldReserved
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.FieldsWriter
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.Step
import okhttp3.HttpUrl
import okhttp3.OkHttp
import okhttp3.Request
import java.io.IOException

/** What OkHttp says it is, where the app says nothing: a server that knows the app by it goes on knowing it. */
private val OKHTTP_NAME = "okhttp/${OkHttp.VERSION}"

/** The fields the connection writes itself, as OkHttp's Bridge does. */
private val WRITTEN_BY_THE_CONNECTION = setOf("content-length", "transfer-encoding", "connection", "keep-alive")

/** An OkHttp request that the HTTP client cannot send, for [why]: a method or a field that HTTP does not allow. Nothing was sent. */
internal class RequestNotCarried(
    why: IllegalArgumentException,
) : IOException("not sent: $why", why)

/** [request] as the HTTP client takes it, without its content: target, fields, and no redirects, which are [Hops]'. */
internal fun asked(request: Request): HttpRequest =
    try {
        fieldsOf(request, HttpRequest.of(Method(request.method), targetText(request.url)).withRedirects(Redirects.Off))
    } catch (e: IllegalArgumentException) {
        throw RequestNotCarried(e)
    }

private fun fieldsOf(
    request: Request,
    plain: HttpRequest,
): HttpRequest {
    var out = plain
    for ((name, value) in request.headers) {
        val lower = name.lowercase()
        when {
            lower in WRITTEN_BY_THE_CONNECTION -> Unit
            // The content says it (HttpContent), when there is one.
            lower == "content-type" -> if (request.body == null) out = out.withStep(FieldStep(FieldName(name), value))
            lower == "host" -> if (value != hostText(request.url)) throw FieldReserved(FieldName(name))
            value.any { it > '\u007e' } -> out = out.withStep(FieldStep(FieldName(name), value))
            else -> out = out.withField(FieldName(name), value)
        }
    }
    return if (request.header("User-Agent") == null) out.withField(FieldName("user-agent"), OKHTTP_NAME) else out
}

/** Adds one field as the octets OkHttp sends for it: its text in UTF-8. */
private class FieldStep(
    private val name: FieldName,
    private val value: String,
) : Step<FieldsWriter> {
    override fun apply(
        to: FieldsWriter,
        info: CallInfo,
    ) {
        // The longest UTF-8 form of a UTF-16 unit has three bytes.
        val octets = BufferFactory.managed().allocate(maxOf(1, value.length * 3).bytes)
        octets.writeText(value)
        octets.resetForRead()
        to.addBinary(name, octets)
    }
}

private fun hostText(url: HttpUrl): String {
    val host = if (':' in url.host) "[${url.host}]" else url.host
    return if (url.port == HttpUrl.defaultPort(url.scheme)) host else "$host:${url.port}"
}

/**
 * [url] as the HTTP client takes one: without its user and password, which OkHttp does not send either, and with the characters percent-encoded
 * that OkHttp leaves in a query and a URL may not hold (RFC 3986): `|`, `{`, `}`, `^`, a backtick, and a `%` with no two digits after it. What a
 * server decodes is the same; `HttpUrl.toUri()` encodes them too.
 */
internal fun targetText(url: HttpUrl): String {
    val text = withoutUser(url).toString()
    if (text.indices.none { isForbidden(text, it) }) return text
    return buildString(text.length + 8) {
        for (i in text.indices) {
            if (isForbidden(text, i)) {
                append('%').append(text[i].code.toString(16).uppercase())
            } else {
                append(text[i])
            }
        }
    }
}

private fun withoutUser(url: HttpUrl): HttpUrl {
    if (url.username.isEmpty() && url.password.isEmpty()) return url
    val bare = url.newBuilder()
    return bare.username("").password("").build()
}

private fun isForbidden(
    text: String,
    at: Int,
): Boolean =
    when (text[at]) {
        '|', '{', '}', '^', '`', '\\', '"', '<', '>' -> true
        '%' -> !isHexDigit(text, at + 1) || !isHexDigit(text, at + 2)
        else -> false
    }

private fun isHexDigit(
    text: String,
    at: Int,
): Boolean = at < text.length && text[at].let { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
