package com.ditchoom.http.okhttp

import com.ditchoom.io.write
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody
import retrofit2.Call
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.scalars.ScalarsConverterFactory
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.Streaming
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Retrofit over the adapted client: the app's interface and calls do not change, only the line that makes the client. */
class RetrofitTest {
    interface Api {
        @GET("users/{id}")
        suspend fun user(
            @Path("id") id: String,
            @Query("q") q: String,
            @Header("X-One") one: String,
        ): String

        @POST("users")
        fun add(
            @Body user: String,
        ): Call<String>

        @GET("missing")
        suspend fun missing(): String

        @Streaming
        @GET("big")
        suspend fun big(): ResponseBody
    }

    private val rigs = mutableListOf<Rig>()

    @AfterTest
    fun end() = rigs.forEach { it.close() }

    private fun api(): Pair<Rig, Api> {
        val rig =
            Rig {
                when {
                    it.target.startsWith("/users/") -> text("user ${it.target} one=${it.field("x-one")}")
                    it.target == "/users" -> text("added ${it.body}", 201)
                    it.target == "/big" ->
                        respond(head(200, "content-type" to "application/octet-stream")) {
                            repeat(256) {
                                write {
                                    writeBytes(
                                        ByteArray(
                                            64 * 1024,
                                        ),
                                        0,
                                        64 * 1024,
                                    )
                                }.let { }
                            }
                        }
                    else -> text("no such thing", 404)
                }
            }.also { rigs += it }
        val retrofit =
            Retrofit
                .Builder()
                .baseUrl(
                    rig.url("/"),
                ).client(rig.adapted)
                .addConverterFactory(ScalarsConverterFactory.create())
                .build()
        return rig to retrofit.create(Api::class.java)
    }

    @Test
    fun aSuspendCallReadsAConvertedBody() {
        val (rig, api) = api()
        assertEquals("user /users/a%20b?q=1%2B1 one=1", runBlocking { api.user("a b", "1+1", "1") })
        assertEquals("/users/a%20b?q=1%2B1", rig.served.single().target)
    }

    @Test
    fun anEnqueuedCallAnswersItsCallbackWithTheConvertedBodyAndStatus() {
        val (_, api) = api()
        val done = CountDownLatch(1)
        val result = AtomicReference<retrofit2.Response<String>>()
        api.add("""{"name":"Ada"}""").enqueue(
            object : retrofit2.Callback<String> {
                override fun onResponse(
                    call: Call<String>,
                    response: retrofit2.Response<String>,
                ) {
                    result.set(response)
                    done.countDown()
                }

                override fun onFailure(
                    call: Call<String>,
                    t: Throwable,
                ) = done.countDown()
            },
        )
        assertTrue(done.await(30, TimeUnit.SECONDS))
        assertEquals(201, result.get().code())
        assertEquals("""added {"name":"Ada"}""", result.get().body())
    }

    @Test
    fun anErrorStatusIsAnHttpExceptionWithTheErrorText() {
        val (_, api) = api()
        val e = assertFailsWith<HttpException> { runBlocking { api.missing() } }
        assertEquals(404, e.code())
        assertEquals("no such thing", e.response()?.errorBody()?.string())
    }

    @Test
    fun aStreamedDownloadIsReadWithoutBeingHeldWhole() {
        val (_, api) = api()
        val body = runBlocking { api.big() }
        var total = 0L
        body.use {
            val source = it.source()
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val n = source.read(buffer)
                if (n < 0) break
                total += n
            }
        }
        assertEquals(256L * 64 * 1024, total)
    }
}
