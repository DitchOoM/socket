package com.ditchoom.http.okhttp

import com.ditchoom.buffer.bytes
import com.ditchoom.http.client.HttpSettings
import mockwebserver3.MockResponse
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.ProtocolException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Answers as an app sees them, next to plain OkHttp's, from servers that send exactly these bytes. */
class AnswerTests {
    private val rig = Http1Rig()

    @AfterTest
    fun end() = rig.close()

    private fun answering(text: String): RawServer =
        rig.raw {
            if (request()) say(text)
        }

    private data class Looked(
        val code: Int,
        val length: Long,
        val body: String,
    )

    private fun looked(
        text: String,
        method: String = "GET",
    ): Pair<Looked, Looked> {
        val server = answering(text)
        val answers =
            listOf(http1(), http1().over(rig.http)).map { client ->
                client.newCall(get(server.url) { method(method, null) }).execute().use {
                    Looked(it.code, it.body.contentLength(), it.body.string())
                }
            }
        return answers[0] to answers[1]
    }

    @Test
    fun anAnswerWithoutContentHasLengthZero() {
        for ((text, method) in listOf(
            "HTTP/1.1 200 OK\r\nContent-Length: 1234\r\n\r\n" to "HEAD",
            "HTTP/1.1 404 Nope\r\nContent-Length: 1234\r\n\r\n" to "HEAD",
            "HTTP/1.1 204 No Content\r\nETag: \"a\"\r\n\r\n" to "GET",
            "HTTP/1.1 205 Reset\r\nContent-Length: 0\r\n\r\n" to "GET",
        )) {
            val (a, b) = looked(text, method)
            assertEquals(a, b, "$method $text")
        }
    }

    @Test
    fun aFieldsValueIsReadAsUtf8() {
        val server = answering("HTTP/1.1 200 OK\r\nX-Name: Zo\u00eb\r\nContent-Length: 0\r\n\r\n")
        val call = http1().over(rig.http).newCall(get(server.url))
        call.execute().use { assertEquals("Zo\u00eb", it.header("X-Name")) }
    }

    /** What reading [text] throws, from plain OkHttp and from the adapter. */
    private fun cut(text: String): Pair<IOException, IOException> {
        val server = answering(text)
        val thrown = listOf(http1(), http1().over(rig.http)).map { assertFailsWith<IOException>(text) { it.text(get(server.url)) } }
        return thrown[0] to thrown[1]
    }

    @Test
    fun aContentTheServerCutSaysSoWhateverItsStatus() {
        for (status in listOf("200 OK", "500 No")) {
            val (a, b) = cut("HTTP/1.1 $status\r\nContent-Length: 10\r\n\r\nabc")
            assertEquals(ProtocolException::class, a::class)
            assertEquals(a::class, b::class, status)
            assertEquals(a.message, b.message, status)
        }
    }

    @Test
    fun aProxysChallengeWithoutAProxyIsAProtocolExceptionAsWithOkHttp() {
        val (a, b) = cut("HTTP/1.1 407 Proxy\r\nContent-Length: 1\r\n\r\nx")
        assertEquals(a::class, b::class)
        assertEquals(a.message, b.message)
    }

    private val big = "x".repeat(300_000)

    @Test
    fun anErrorAnswerIsReadWholeUpToMaxContentBytes() {
        val server =
            rig.mock {
                MockResponse
                    .Builder()
                    .code(500)
                    .body(big)
                    .build()
            }
        http1().over(rig.http).newCall(get(server.url("/").toString())).execute().use {
            assertEquals(500, it.code)
            assertEquals(big.length.toLong(), it.body.contentLength())
            assertEquals(big, it.body.string())
        }
    }

    @Test
    fun aLongerOneFailsAtTheBoundAndNamesIt() {
        Http1Rig(HttpSettings.Default.withMaxContentBytes(100_000.bytes)).use { small ->
            val server =
                small.mock {
                    MockResponse
                        .Builder()
                        .code(500)
                        .body(big)
                        .build()
                }
            http1().over(small.http).newCall(get(server.url("/").toString())).execute().use {
                assertEquals(500, it.code)
                assertContains(assertFailsWith<ProtocolException> { it.body.string() }.message.orEmpty(), "maxContentBytes")
            }
        }
    }

    // ── a connection that ends without an answer ─────────────────────────────────────────────────────────────────

    /** Its first connection answers once, takes a second request and ends; every other one answers. */
    private fun losing(): RawServer =
        rig.raw { number ->
            if (number == 1) {
                if (request()) say(OK)
                request().let { }
            } else {
                while (request()) say(OK)
            }
        }

    @Test
    fun aLostGetIsAskedAgainUnlessTheAppSaidNotTo() {
        val again = losing()
        val retrying = http1().over(rig.http)
        assertEquals(listOf("ok", "ok"), List(2) { retrying.text(get(again.url)) })
        assertEquals(3, again.heads.size)

        for (client in listOf(http1 { retryOnConnectionFailure(false) }, http1 { retryOnConnectionFailure(false) }.over(rig.http))) {
            val once = losing()
            assertEquals("ok", client.text(get(once.url)))
            val thrown = assertFailsWith<IOException> { client.text(get(once.url)) }
            assertEquals(IOException::class, thrown::class, "no ProtocolException: a retry may be made for this one")
            assertEquals("unexpected end of stream on ${once.url}...", thrown.message)
            assertEquals(2, once.heads.size, "the server had the second request once")
        }
    }

    @Test
    fun aLostPostIsNotAskedAgainAndSaysThatTheServerMayHaveIt() {
        val server = losing()
        val client = http1().over(rig.http)
        assertEquals("ok", client.text(get(server.url)))
        val thrown = assertFailsWith<IOException> { client.text(get(server.url) { post("b".toRequestBody()) }) }
        assertEquals("unexpected end of stream on ${server.url}...", thrown.message)
        val ours = generateSequence<Throwable>(thrown) { it.cause }.filterIsInstance<HttpCallFailure>().single()
        assertEquals(HttpCallFailure.NoResponse::class, ours::class)
        assertEquals(2, server.heads.size)
    }

    private companion object {
        const val OK = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
    }
}
