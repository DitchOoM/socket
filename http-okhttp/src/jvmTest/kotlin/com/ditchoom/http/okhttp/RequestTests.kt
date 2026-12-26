package com.ditchoom.http.okhttp

import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.OkHttp
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/** What a server gets of the requests that OkHttp sends and that the HTTP client's own API would refuse or change. */
class RequestTests {
    private val rig = Http1Rig()

    @AfterTest
    fun end() = rig.close()

    private val seen = CopyOnWriteArrayList<RecordedRequest>()
    private val server by lazy {
        rig.mock {
            seen += it
            MockResponse.Builder().body("ok").build()
        }
    }
    private val plain = http1()
    private val adapted = plain.over(rig.http)

    /** [request] as the server got it from plain OkHttp and from the adapter. */
    private fun both(request: Request): Pair<RecordedRequest, RecordedRequest> {
        seen.clear()
        assertEquals("ok", plain.text(request))
        assertEquals("ok", adapted.text(request))
        return seen[0] to seen[1]
    }

    private fun url(rest: String) = "http://127.0.0.1:${server.port}$rest"

    @Test
    fun aQueryArrivesWithTheSameMeaningAndByteForByteWhereAUrlMayHoldIt() {
        for (rest in listOf("/a%20b?q=[1]&r=%C3%A9", "/p?x='1'&y=(2)*", "/a%7Cb", "/?", "/u?a=\u00e9")) {
            val (a, b) = both(get(url(rest)))
            assertEquals(a.target, b.target)
        }
        val encoded =
            mapOf(
                "/q?x=a|b" to "/q?x=a%7Cb",
                "/q?x={a}" to "/q?x=%7Ba%7D",
                "/q?x=a^b`c" to "/q?x=a%5Eb%60c",
                "/q?x=%zz&y=100%" to "/q?x=%25zz&y=100%25",
                "/q?x=%4" to "/q?x=%254",
            )
        for ((rest, target) in encoded) {
            val (a, b) = both(get(url(rest)))
            assertEquals(target, b.target)
            assertEquals(a.url.queryParameter("x"), b.url.queryParameter("x"), "what the server decodes")
        }
    }

    @Test
    fun aUserInTheUrlIsLeftOutAsOkHttpLeavesItOut() {
        val (a, b) = both(get("http://user:secret@127.0.0.1:${server.port}/x"))
        assertEquals(a.target, b.target)
        assertEquals(null, b.headers["Authorization"])
    }

    @Test
    fun aContentTypeOnAGetAndTextOutsideAsciiArrive() {
        val request =
            get(url("/")) {
                headers(
                    Headers
                        .Builder()
                        .add("Content-Type", "application/json")
                        .addUnsafeNonAscii("X-Name", "Zo\u00eb \ud83d\ude00")
                        .build(),
                )
            }
        val (a, b) = both(request)
        assertEquals("application/json", b.headers["Content-Type"])
        assertEquals("Zo\u00eb \ud83d\ude00", b.headers["X-Name"])
        assertEquals(a.headers["X-Name"], b.headers["X-Name"])
        assertEquals(null, b.headers["Content-Length"], "a request with no content says none")
    }

    @Test
    fun theUserAgentIsOkHttpsUnlessTheAppNamedOne() {
        val (a, b) = both(get(url("/")))
        assertEquals("okhttp/${OkHttp.VERSION}", b.headers["User-Agent"])
        assertEquals(a.headers["User-Agent"], b.headers["User-Agent"])
        assertEquals("Shop/3", both(get(url("/")) { header("User-Agent", "Shop/3") }).second.headers["User-Agent"])
    }

    /** What [request] comes to with `enqueue`: an exception that is no IOException is thrown on the dispatcher's thread, which ends an app. */
    private fun enqueued(request: Request): Throwable {
        val failed = CompletableFuture<Throwable>()
        val uncaught = CompletableFuture<Throwable>()
        val threads =
            java.util.concurrent.Executors.newSingleThreadExecutor { task ->
                Thread(task).apply { setUncaughtExceptionHandler { _, e -> uncaught.complete(e).let { } } }
            }
        plain
            .newBuilder()
            .dispatcher(okhttp3.Dispatcher(threads))
            .build()
            .over(rig.http)
            .newCall(request)
            .enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) = failed.complete(e).let { }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) = response.close()
                },
            )
        val thrown = failed.get(30, TimeUnit.SECONDS)
        threads.shutdown()
        assertEquals(true, threads.awaitTermination(30, TimeUnit.SECONDS))
        assertEquals(false, uncaught.isDone, "nothing was thrown on the dispatcher's thread")
        return thrown
    }

    @Test
    fun whatCannotBeSentIsAnIOExceptionAndNeverEndsTheDispatchersThread() {
        val control = Headers.Builder().addUnsafeNonAscii("X-U", "a\u0001b").build()
        val controlBeyondAscii = Headers.Builder().addUnsafeNonAscii("X-U", "\u00e9\u0001").build()
        for (request in listOf(
            get(url("/")) { headers(control) },
            get(url("/")) { headers(controlBeyondAscii) },
            get(url("/")) { header("Host", "other.example") },
            get(url("/")) { method("NO SPACE", null) },
        )) {
            assertFailsWith<IOException> { adapted.text(request) }
            assertIs<IOException>(enqueued(request))
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aRequestBodyThatFailsInTheMiddleNeverLooksWholeToTheServer() {
        val why = IOException("the file went away")
        val failing =
            object : RequestBody() {
                override fun contentType() = null

                override fun writeTo(sink: BufferedSink) {
                    sink.writeUtf8("half").flush()
                    throw why
                }
            }
        assertSame(why, assertFailsWith<IOException> { adapted.text(get(url("/")) { post(failing) }) })
        // MockWebServer records a request once its content is whole.
        assertEquals("ok", adapted.text(get(url("/after"))))
        assertEquals(listOf("/after"), seen.map { it.target })
    }
}
