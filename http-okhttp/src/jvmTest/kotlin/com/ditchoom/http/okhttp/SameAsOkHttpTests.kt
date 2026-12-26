package com.ditchoom.http.okhttp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.io.write
import com.ditchoom.sansio.FieldName
import okhttp3.Authenticator
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The same calls through plain OkHttp and through the adapter, against one of this library's own servers: an app cannot tell them apart. */
class SameAsOkHttpTests {
    private val rigs = mutableListOf<Rig>()

    private fun rig(handler: suspend com.ditchoom.http.h2.server.Http2ServerExchange.(Served) -> com.ditchoom.http.Responded): Rig =
        Rig(handler = handler).also {
            rigs +=
                it
        }

    @AfterTest
    fun end() = rigs.forEach { it.close() }

    private fun Rig.get(
        path: String,
        vararg fields: Pair<String, String>,
    ) = Request
        .Builder()
        .url(url(path))
        .apply { for ((n, v) in fields) addHeader(n, v) }
        .build()

    @Test
    fun aGetWithAQueryAndFields() {
        val rig = rig { text("hello ${it.target} ${it.field("x-one")}", 200, "x-answer" to "yes", "x-answer" to "twice") }
        val seen = rig.same { rig.get("/users/a%20b?q=1%2B1&r=%C3%A9", "x-one" to "1", "accept" to "text/plain") }
        assertEquals(200, seen.code)
        assertEquals("hello /users/a%20b?q=1%2B1&r=%C3%A9 1", seen.body)
        assertEquals(2, seen.headers.count { it.first == "x-answer" }, "two fields of one name stay two")
        assertEquals("h2", seen.protocol)
    }

    @Test
    fun aPostWithAKnownLengthAndOneWithoutAnyLength() {
        val rig = rig { text("got ${it.body.length} of ${it.field("content-type")} ${it.field("content-length")}") }
        val json = "application/json; charset=utf-8".toMediaType()
        rig.same {
            Request
                .Builder()
                .url(rig.url("/a"))
                .post("""{"a":1}""".toRequestBody(json))
                .build()
        }
        val unknown =
            object : okhttp3.RequestBody() {
                override fun contentType() = json

                override fun writeTo(sink: okio.BufferedSink) {
                    sink.writeUtf8("one,")
                    sink.flush()
                    sink.writeUtf8("two")
                }
            }
        val seen =
            rig.same {
                Request
                    .Builder()
                    .url(rig.url("/b"))
                    .put(unknown)
                    .build()
            }
        assertEquals("got 7 of application/json; charset=utf-8 null", seen.body)
    }

    @Test
    fun errorStatusesAreAnswersWithTheirText() {
        val rig =
            rig {
                when (it.target) {
                    "/404" -> text("no such thing", 404)
                    "/500" -> text("it broke", 500, "retry-after" to "3")
                    else -> text("teapot", 418)
                }
            }
        for (path in listOf("/404", "/500", "/418")) rig.same { rig.get(path) }
    }

    @Test
    fun noContentAnswersAndHeadHaveNoBody() {
        val rig =
            rig {
                when (it.method) {
                    "HEAD" -> respond(head(200, "content-length" to "5", "x-head" to "1"))
                    else -> respond(head(204, "x-none" to "1"))
                }
            }
        rig.same {
            Request
                .Builder()
                .url(rig.url("/h"))
                .head()
                .build()
        }
        // An empty body with no media type: OkHttp sends no `content-type`, this client has no way to send content without one (it says the
        // type HTTP assumes for content that names none, application/octet-stream); the length, 0, is said by both.
        rig.same(ignoring = setOf("content-type")) {
            Request
                .Builder()
                .url(rig.url("/n"))
                .delete()
                .build()
        }
        rig.same(ignoring = setOf("content-type")) {
            Request
                .Builder()
                .url(rig.url("/n"))
                .post("".toRequestBody())
                .build()
        }
    }

    @Test
    fun redirectsAreFollowedAsOkHttpFollowsThem() {
        val rig =
            rig {
                when (it.target) {
                    "/start" -> respond(head(302, "location" to "/middle", "set-cookie" to "a=1; Path=/"))
                    "/middle" -> respond(head(301, "location" to "http://localhost:$portOfRig/end"))
                    "/end" -> text("arrived with auth=${it.field("authorization")} cookie=${it.field("cookie")} method=${it.method}")
                    "/post303" -> respond(head(303, "location" to "/end"))
                    "/post307" -> respond(head(307, "location" to "/echo"))
                    "/echo" -> text("echo ${it.method} ${it.body}")
                    else -> text("other", 404)
                }
            }
        portOfRig = rig.port
        val seen = rig.same(rig.pair { cookieJar(jarOf()) }) { rig.get("/start", "authorization" to "secret") }
        assertEquals(listOf(301, 302), seen.redirectedFrom.sorted())
        assertTrue(seen.url.endsWith("/end"), seen.url)
        // A 303 turns a POST into a GET; a 307 keeps the method and sends the content again.
        assertTrue(
            rig
                .same {
                    Request
                        .Builder()
                        .url(rig.url("/post303"))
                        .post("abc".toRequestBody())
                        .build()
                }.body
                .endsWith("method=GET"),
        )
        assertEquals(
            "echo POST abc",
            rig
                .same {
                    Request
                        .Builder()
                        .url(rig.url("/post307"))
                        .post("abc".toRequestBody("text/plain".toMediaType()))
                        .build()
                }.body,
        )
    }

    @Test
    fun redirectsNotFollowedAreTheAnswer() {
        val rig = rig { respond(head(302, "location" to "/elsewhere")) }
        val clients = rig.pair { followRedirects(false) }
        val seen = rig.same(clients) { rig.get("/x") }
        assertEquals(302, seen.code)
    }

    @Test
    fun cookiesAreSentBackAndAuthenticatorsAnswerA401() {
        val rig =
            rig {
                when {
                    it.target == "/login" -> respond(head(200, "set-cookie" to "session=abc; Path=/", "content-length" to "0"))
                    it.target == "/me" && it.field("cookie") == "session=abc" -> text("me")
                    it.target == "/vault" && it.field("authorization") == "Bearer fresh" -> text("opened")
                    it.target == "/vault" -> text("who", 401, "www-authenticate" to "Bearer")
                    else -> text("no cookie", 403)
                }
            }
        val clients = rig.pair { cookieJar(jarOf()) }
        rig.same(clients) { rig.get("/login") }
        assertEquals("me", rig.same(clients) { rig.get("/me") }.body)
        val authenticating =
            rig.pair {
                authenticator(
                    Authenticator { _, response ->
                        if (response.request.header("Authorization") !=
                            null
                        ) {
                            null
                        } else {
                            response.request
                                .newBuilder()
                                .header("Authorization", "Bearer fresh")
                                .build()
                        }
                    },
                )
            }
        val seen = rig.same(authenticating) { rig.get("/vault") }
        assertEquals("opened", seen.body)
        assertEquals(listOf(401), seen.redirectedFrom)
    }

    @Test
    fun gzipIsUnpackedOnceWhenOkHttpAskedForItAndNeverWhenTheAppDid() {
        val packed = gzip("the quick brown fox ".repeat(100))
        val rig =
            rig {
                if (it.field("accept-encoding")?.contains("gzip") == true) {
                    respond(
                        head(200, "content-encoding" to "gzip", "content-type" to "text/plain"),
                    ) { write { writeBytes(packed, 0, packed.size) }.let { } }
                } else {
                    text("not packed")
                }
            }
        // The app said nothing: both ask for gzip and unpack it, and the fields that described the packed content are gone.
        val seen = rig.same { rig.get("/z") }
        assertEquals("the quick brown fox ".repeat(100), seen.body)
        assertTrue(seen.headers.none { it.first == "content-encoding" || it.first == "content-length" }, "${seen.headers}")
        // The app asked for gzip itself: it gets the packed bytes as sent, and the fields.
        val raw =
            rig.pair().let { (plain, adapted) ->
                plain.newCall(rig.get("/z", "accept-encoding" to "gzip")).execute().use { it.body.bytes() } to
                    adapted.newCall(rig.get("/z", "accept-encoding" to "gzip")).execute().use { it.body.bytes() }
            }
        assertTrue(raw.first.contentEquals(packed) && raw.second.contentEquals(packed), "the packed bytes as sent")
    }

    @Test
    fun trailersAreTheAppsOnceTheContentWasRead() {
        val rig =
            rig {
                respond(head(200, "content-type" to "text/plain")) {
                    write { writeText("body") }.let { }
                    val trailer = FieldList(BufferFactory.managed())
                    trailer.add(FieldName("x-checksum"), "42")
                    closeWrite(trailer).let { }
                }
            }
        val seen = rig.same { rig.get("/t") }
        assertEquals(listOf("x-checksum" to "42"), seen.trailers)
    }

    @Test
    fun anInterceptorSeesTheSameRequestAndResponseAndAnEventListenerTheSameCalls() {
        val rig = rig { text("intercepted ${it.field("x-added")}") }
        val log = mutableListOf<String>()
        val clients =
            rig.pair {
                addInterceptor { chain ->
                    val response =
                        chain.proceed(
                            chain
                                .request()
                                .newBuilder()
                                .header("x-added", "yes")
                                .build(),
                        )
                    response.newBuilder().header("x-seen-code", response.code.toString()).build()
                }
                eventListenerFactory {
                    object : okhttp3.EventListener() {
                        override fun callStart(call: okhttp3.Call) {
                            log += "start"
                        }

                        override fun responseHeadersEnd(
                            call: okhttp3.Call,
                            response: okhttp3.Response,
                        ) {
                            log += "head"
                        }

                        override fun responseBodyEnd(
                            call: okhttp3.Call,
                            byteCount: Long,
                        ) {
                            log += "body $byteCount"
                        }

                        override fun callEnd(call: okhttp3.Call) {
                            log += "end"
                        }
                    }
                }
            }
        val seen = rig.same(clients) { rig.get("/i") }
        assertEquals("intercepted yes", seen.body)
        assertEquals("200", seen.headers.first { it.first == "x-seen-code" }.second)
        // start/head/end and the content's end are all reported, for both clients.
        val half = log.size / 2
        assertEquals(
            log.take(half).filter { it != "end" && it != "head" }.toSet(),
            log.drop(half).filter { it != "end" && it != "head" }.toSet(),
        )
        assertTrue(log.containsAll(listOf("start", "head", "end")))
    }

    private var portOfRig = 0

    private fun gzip(text: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        java.util.zip
            .GZIPOutputStream(out)
            .use { it.write(text.toByteArray()) }
        return out.toByteArray()
    }

    private fun jarOf(): CookieJar =
        object : CookieJar {
            private val store = mutableListOf<Cookie>()

            override fun saveFromResponse(
                url: HttpUrl,
                cookies: List<Cookie>,
            ) {
                store += cookies
            }

            override fun loadForRequest(url: HttpUrl): List<Cookie> = store.filter { it.matches(url) }
        }
}
