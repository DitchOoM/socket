package com.ditchoom.http.okhttp

import com.ditchoom.http.client.HttpSettings
import com.ditchoom.tcp.TlsConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.asExecutor
import mockwebserver3.MockResponse
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.RequestBody
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.BufferedSink
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What a call waits for never needs a thread that callers hold. Each test takes EVERY thread of the pools first (a barrier that only opens
 * when all of them are in it), and only then makes a call on each: a call that needs one of those threads can never end.
 */
class FullPoolsTests {
    private val rig = Http1Rig()

    @AfterTest
    fun end() = rig.close()

    private val server by lazy {
        rig.mock(Protocol.H2_PRIOR_KNOWLEDGE) { MockResponse.Builder().body("${it.body?.size ?: 0}").build() }
    }
    private val url by lazy { server.url("/").toString() }

    private fun client(configure: OkHttpClient.Builder.() -> Unit = {}): OkHttpClient =
        OkHttpClient
            .Builder()
            .protocols(listOf(Protocol.H2_PRIOR_KNOWLEDGE))
            .apply(configure)
            .build()
            .over(rig.http)

    /** Runs [call] on all the threads of [pools] at once, and answers what each came to. */
    private fun <T> onEveryThreadOf(
        vararg pools: Pair<CoroutineDispatcher, Int>,
        call: (Int) -> T,
    ): List<T> {
        val all = CyclicBarrier(pools.sumOf { it.second })
        var number = 0
        val calls =
            pools.flatMap { (pool, threads) ->
                List(threads) {
                    val mine = number++
                    CompletableFuture.supplyAsync({
                        all.await(HANG, TimeUnit.SECONDS)
                        call(mine)
                    }, pool.asExecutor())
                }
            }
        return calls.map { it.get(HANG, TimeUnit.SECONDS) }
    }

    private val default = Dispatchers.Default to maxOf(2, Runtime.getRuntime().availableProcessors())
    private val io = Dispatchers.IO to maxOf(64, Runtime.getRuntime().availableProcessors())

    /** 512 KiB in pieces: together the uploads are more than a socket takes at once, so writers wait for the connection. */
    private class Pieces(
        private val before: () -> Unit = {},
    ) : RequestBody() {
        override fun contentType() = null

        override fun writeTo(sink: BufferedSink) {
            before()
            val piece = ByteArray(8 * 1024)
            repeat(64) { sink.write(piece).flush() }
        }
    }

    @Test
    fun callsWithoutContentWhileAllOfDefaultAndIoWaitInCalls() {
        val answers = onEveryThreadOf(default, io) { client().text(get(url)) }
        assertEquals(List(default.second + io.second) { "0" }, answers)
    }

    @Test
    fun uploadsWhileAllOfDefaultAndIoWaitInCalls() {
        val shared = client()
        val answers = onEveryThreadOf(default, io) { shared.text(get(url) { post(Pieces()) }) }
        assertEquals(List(default.second + io.second) { "524288" }, answers)
    }

    /** The first call of all: the name is looked up, the connection opened and the TLS handshake made while no shared thread is free. */
    @Test
    fun theFirstCallsOverTlsToANameWhileAllOfDefaultAndIoWaitInCalls() {
        val held = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val certificates = HandshakeCertificates.Builder().heldCertificate(held).build()
        Http1Rig(HttpSettings.Default.withTls(TlsConfig.Insecure)).use { secure ->
            val https =
                secure.mock(Protocol.HTTP_2, { useHttps(certificates.sslSocketFactory()) }) {
                    MockResponse.Builder().body("${it.body?.size ?: 0}").build()
                }
            val client = OkHttpClient().over(secure.http)
            val request = get("https://localhost:${https.port}/") { post(Pieces()) }
            val answers = onEveryThreadOf(default, io) { client.text(request) }
            assertEquals(List(default.second + io.second) { "524288" }, answers)
        }
    }

    @Test
    fun callsMadeInsideInterceptorsAndInsideRequestBodies() {
        // A server of its own, so that the calls inside need no stream of the connection that the calls around them fill.
        val tokens = rig.mock(Protocol.H2_PRIOR_KNOWLEDGE) { MockResponse.Builder().body("${it.body?.size ?: 0}").build() }
        val inside = get(tokens.url("/").toString()) { post(Pieces()) }
        val inner = client()
        val outer =
            client {
                addInterceptor(
                    Interceptor { chain ->
                        val token = inner.text(inside)
                        chain.proceed(
                            chain
                                .request()
                                .newBuilder()
                                .header("token", token)
                                .build(),
                        )
                    },
                )
            }
        // Every outer body is being written before one of them asks for a call of its own.
        val writing = CyclicBarrier(NESTED)
        val answers =
            onEveryThreadOf(Dispatchers.IO.limitedParallelism(NESTED) to NESTED) {
                outer.text(
                    get(url) {
                        post(
                            Pieces {
                                writing.await(HANG, TimeUnit.SECONDS)
                                assertEquals("524288", inner.text(inside))
                            },
                        )
                    },
                )
            }
        assertEquals(List(NESTED) { "524288" }, answers)
    }

    @Test
    fun anExecutorOfOneThread() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val upload = get(url) { post(Pieces()) }
            assertEquals(listOf("524288"), onEveryThreadOf(executor.asCoroutineDispatcher() to 1) { client().text(upload) })
        } finally {
            executor.shutdown()
        }
    }

    private companion object {
        /** A guard against a hang, in seconds: nothing is paced by it. */
        const val HANG = 60L

        /** Bodies that each wait for a call with a body of its own: more than a set of 64 threads could write. */
        const val NESTED = 65
    }
}
