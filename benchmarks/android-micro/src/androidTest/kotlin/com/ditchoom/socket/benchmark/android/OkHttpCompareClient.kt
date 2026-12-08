package com.ditchoom.socket.benchmark.android

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okio.blackholeSink
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * OkHttp (the Maven Central release the benchmark module names), the third stack of the comparison. One client, so one
 * connection pool and one dispatcher, with the HTTP cache off (the default: no `Cache`) and the connection kept.
 *
 * HTTP/1.1 and HTTP/2 only: OkHttp has no HTTP/3 and none is substituted (see [unsupported]). Every response's negotiated
 * protocol is checked, as Cronet's is. HTTP/2 over TLS offers h2 with an http/1.1 fallback and fails the request if it
 * lands on anything else; cleartext HTTP/2 is prior knowledge (h2c), which OkHttp can do and Cronet cannot.
 *
 * [blocking] picks how a call is made: `false` is OkHttp's usual form, `Call.enqueue` with a callback that reads the body
 * on the dispatcher's thread; `true` is `Call.execute` on the caller's own thread. The body is drained into okio's
 * `blackholeSink`, which takes the segments of the source's buffer without copying them into anything.
 *
 * [perHost] raises the dispatcher's per-host limit (5 by default, which would cap 64 concurrent calls at 5 connections
 * over HTTP/1.1). Over HTTP/1.1 OkHttp then opens up to [perHost] connections to the one origin, where this library's
 * pool and Chromium's cap at 6: that is OkHttp's own behaviour with the limit lifted, and the c64 row says so.
 */
internal class OkHttpCompareClient(
    private val target: CompareTarget,
    private val proto: Proto,
    private val blocking: Boolean,
    perHost: Int = DEFAULT_PER_HOST,
) : CompareClient {
    override val label = "okhttp-${proto.alpn}" + (if (blocking) "-blocking" else "")
    private val base = (if (target.tls) "https://" else "http://") + target.authority

    private val expected: Protocol =
        when (proto) {
            Proto.H1 -> Protocol.HTTP_1_1
            // Over cleartext OkHttp reports an HTTP/2 response as h2_prior_knowledge: the protocol it was told to start with.
            Proto.H2 -> if (target.tls) Protocol.HTTP_2 else Protocol.H2_PRIOR_KNOWLEDGE
            Proto.H3 -> error(unsupported(Proto.H3))
        }

    private val dispatcher =
        Dispatcher().also {
            it.maxRequests = maxOf(perHost, MIN_MAX_REQUESTS)
            it.maxRequestsPerHost = perHost
        }

    private val resolver =
        Dns { host ->
            if (host == CompareTarget.NAME) listOf(InetAddress.getByName(target.address)) else Dns.SYSTEM.lookup(host)
        }

    private val offered: List<Protocol> =
        when {
            proto == Proto.H1 -> listOf(Protocol.HTTP_1_1)
            target.tls -> listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
            else -> listOf(Protocol.H2_PRIOR_KNOWLEDGE)
        }

    /** The client, exposed so the connect phase can drop its idle connections between samples. */
    val client: OkHttpClient =
        OkHttpClient
            .Builder()
            .cache(null)
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(perHost, 5, TimeUnit.MINUTES))
            .dns(resolver)
            .protocols(offered)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()

    override suspend fun get(path: String): Long {
        val call =
            client.newCall(
                Request
                    .Builder()
                    .url(base + path)
                    .get()
                    .build(),
            )
        if (blocking) return drain(call.execute())
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) = continuation.resumeWithException(e)

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val bytes =
                            try {
                                drain(response)
                            } catch (t: Throwable) {
                                continuation.resumeWithException(t)
                                return
                            }
                        continuation.resume(bytes)
                    }
                },
            )
        }
    }

    private fun drain(response: Response): Long =
        response.use {
            check(it.code == 200) { "okhttp status ${it.code}" }
            check(it.protocol == expected) {
                "okhttp negotiated '${it.protocol}', wanted '$expected'"
            }
            it.body.source().readAll(blackholeSink())
        }

    /** Closes every pooled connection, so the next request opens a new one (the client's TLS session cache stays). */
    fun dropConnections() = client.connectionPool.evictAll()

    override fun close() {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    companion object {
        const val DEFAULT_PER_HOST = 64
        private const val MIN_MAX_REQUESTS = 128

        /** What a stack row says where OkHttp cannot take part. */
        fun unsupported(proto: Proto): String = "OkHttp has no ${proto.alpn} (HTTP/3): none, not substituted"
    }
}
