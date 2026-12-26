package com.ditchoom.http.okhttp

import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** What an app sees of a response it read to its end. */
data class Seen(
    val code: Int,
    val message: String,
    val protocol: String,
    val headers: List<Pair<String, String>>,
    val body: String,
    val trailers: List<Pair<String, String>>,
    val url: String,
    val redirectedFrom: List<Int>,
)

fun Headers.pairs(): List<Pair<String, String>> = (0 until size).map { name(it).lowercase() to value(it) }

private fun Protocol.normalized(): String = if (this == Protocol.H2_PRIOR_KNOWLEDGE) Protocol.HTTP_2.toString() else toString()

fun Response.seen(): Seen =
    use {
        val text = body.string()
        val prior = generateSequence(priorResponse) { it.priorResponse }.map { it.code }.toList()
        Seen(code, message, protocol.normalized(), headers.pairs(), text, trailers().pairs(), request.url.toString(), prior)
    }

/** What came of a call: what the app saw, or the exception it caught. */
sealed interface Came {
    data class Saw(
        val seen: Seen,
    ) : Came

    class Threw(
        val error: Throwable,
    ) : Came {
        override fun toString(): String = "Threw($error)"
    }
}

fun OkHttpClient.came(request: Request): Came =
    try {
        Came.Saw(newCall(request).execute().seen())
    } catch (e: Throwable) {
        Came.Threw(e)
    }

/** The same OkHttp client twice, from a configuration that makes its own state each time: plain, and sent through our client. */
fun Rig.pair(configure: OkHttpClient.Builder.() -> Unit = {}): Pair<OkHttpClient, OkHttpClient> {
    val first = plain.newBuilder().apply(configure).build()
    val second =
        plain
            .newBuilder()
            .apply(configure)
            .build()
            .over(http)
    return first to second
}

/**
 * Makes [request] (made twice, as a body may be sent once) through plain OkHttp and through the adapter, and answers what each came to.
 * The server saw two requests: the same method, target, fields (but those a client may say of itself) and content.
 */
fun Rig.both(
    clients: Pair<OkHttpClient, OkHttpClient> = pair(),
    ignoring: Set<String> = emptySet(),
    request: () -> Request,
): Pair<Came, Came> {
    val before = served.size
    val a = clients.first.came(request())
    val b = clients.second.came(request())
    val seenByServer = served.drop(before)
    if (seenByServer.size == 2) {
        val (p, q) = seenByServer
        assertEquals(p.method, q.method, "method")
        assertEquals(p.target, q.target, "target")
        assertEquals(
            p.comparable().filterNot { it.first in ignoring },
            q.comparable().filterNot { it.first in ignoring },
            "fields the server saw",
        )
        assertEquals(p.bodyBytes, q.bodyBytes, "bytes of content the server saw")
        assertEquals(p.body, q.body, "content the server saw")
    }
    return a to b
}

/** Both calls were answered, and an app cannot tell them apart. */
fun Rig.same(
    clients: Pair<OkHttpClient, OkHttpClient> = pair(),
    ignoring: Set<String> = emptySet(),
    request: () -> Request,
): Seen {
    val (a, b) = both(clients, ignoring, request)
    val plainSeen = (a as? Came.Saw ?: error("plain OkHttp threw: $a")).seen
    val adaptedSeen = (b as? Came.Saw ?: error("the adapter threw: $b")).seen
    assertEquals(plainSeen, adaptedSeen)
    return adaptedSeen
}

fun <T : Any> assertNotNullValue(
    value: T?,
    message: String,
): T = assertNotNull(value, message)
