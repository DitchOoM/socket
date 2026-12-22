@file:OptIn(
    com.ditchoom.http.ExperimentalHttpApi::class,
    com.ditchoom.io.ExperimentalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.benchmark

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Url
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.get
import com.ditchoom.http.client.httpClient
import com.ditchoom.http.client.send
import com.ditchoom.io.readEach
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.blackholeSink
import java.io.IOException
import java.lang.management.ManagementFactory
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * This library's [HttpClient] and OkHttp on the same calls to the same server, interleaved in one process, and what a call costs each: wall
 * time, this process's CPU, bytes allocated on all threads. The server is a process of its own (`server/compare-server.mjs`), so its cost is
 * in the wall time of both and in nobody's CPU or bytes.
 *
 *   ./gradlew :benchmark-jvm:httpClientCompare [-PcompareArgs="<minutes=8> [part of a row's name]"]
 *
 * That is all of it: the program starts the server itself (`node` must be on the PATH) and stops it. It measures only on a quiet machine
 * ([QuietMachine]): it refuses to start on a busy one, and says at the end which rounds others disturbed.
 *
 * Rows: a small answer one at a time and 100 at a time, and one download of 256 MiB, over HTTP/1.1 and HTTP/2, each with the clients' own
 * defaults and with equal limits ([Limits]). Uploads and cold connections run only when the filter names them.
 *
 * Every round runs each row with both clients, and which goes first changes with the round. A row shows the median of the rounds and, in
 * brackets, the smallest and the largest. Each client is used the way its users do: OkHttp blocks the calling thread (`execute`, or `enqueue`
 * for parallel calls), this library suspends it. TLS trusts any certificate in both; whether a cold call resumes an earlier TLS session is
 * left to each library's default.
 */
fun main(args: Array<String>) {
    val minutes = args.getOrElse(0) { "8" }.toDouble()
    val filter = args.getOrElse(1) { "" }
    val machine = QuietMachine()
    machine.requireQuiet()
    CompareServer.start().use { server ->
        machine.watch(server.process)
        val contenders = Limits.entries.associateWith { listOf(Ours(server.port, it), OkHttp(server.port, it)) }
        val chosen = scenarios().filter { if (filter.isEmpty()) it.isUsual else filter in it.name }
        try {
            compare(contenders, chosen, machine, (minutes * 60e9).toLong())
        } finally {
            for (both in contenders.values) for (c in both) c.close()
        }
    }
}

private fun compare(
    contenders: Map<Limits, List<Contender>>,
    scenarios: List<Scenario>,
    machine: QuietMachine,
    budgetNs: Long,
) {
    require(scenarios.isNotEmpty()) { "no scenario has that name" }
    // Warm-up: every scenario with both, twice, thrown away.
    repeat(2) { for (s in scenarios) for (c in contenders.getValue(s.limits)) measure(c, s) }
    val costs = scenarios.associateWith { s -> contenders.getValue(s.limits).associateWith { ArrayList<Cost>() } }
    val others = ArrayList<Double>()
    val start = System.nanoTime()
    // Rounds go in pairs, one with each order, so neither is first more often.
    while (others.isEmpty() || System.nanoTime() - start < budgetNs) {
        for (isReversed in listOf(false, true)) {
            machine.mark()
            for (s in scenarios) {
                val both = contenders.getValue(s.limits)
                for (c in if (isReversed) both.reversed() else both) costs.getValue(s).getValue(c).add(measure(c, s))
            }
            others.add(machine.othersSinceMark())
        }
    }
    println(
        "java ${System.getProperty("java.version")}, OkHttp ${okhttp3.OkHttp.VERSION}, ${others.size} rounds, median [min..max] per call",
    )
    for ((s, both) in costs) {
        for ((c, all) in both) {
            val wall = spread(all.map { it.wallNs / 1_000.0 })
            val cpu = spread(all.map { it.cpuNs / 1_000.0 })
            println("%-46s %-9s wall %s us  cpu %s us  alloc %s B".format(s.name, c.name, wall, cpu, spread(all.map { it.bytes })))
        }
    }
    println("cores other programs used, by round: ${others.joinToString(" ") { "%.1f".format(it) }}")
    val disturbed = others.count { it > machine.quietCores }
    println(if (disturbed == 0) "VALID: quiet in every round" else "NOT VALID: $disturbed of ${others.size} rounds were disturbed")
}

private fun spread(values: List<Double>): String {
    val v = values.sorted()
    val median = (v[(v.size - 1) / 2] + v[v.size / 2]) / 2
    return "%,.1f [%,.1f..%,.1f]".format(median, v.first(), v.last())
}

private enum class What { GetSmall, GetLarge, PostBig, ColdGet }

/** How much a client may do at once. */
private enum class Limits(
    val text: String,
) {
    /** What each comes with: OkHttp 5 calls at once to a server and a 16 MiB window for each HTTP/2 stream; this library 6 connections, or 100 streams of 1 MiB. */
    Defaults("defaults"),

    /** 6 calls at once over HTTP/1.1, 100 over HTTP/2, 16 MiB for each stream: OkHttp's window cannot be changed, so this library takes it over. */
    Equal("equal limits"),
}

/** What is asked: [calls] in one measurement, [parallel] of them at a time. */
private class Scenario(
    says: String,
    val version: HttpVersion,
    val what: What,
    val calls: Int,
    val limits: Limits,
    val parallel: Int = 1,
    /** Run when no filter is given. */
    val isUsual: Boolean = true,
) {
    val name = "$says, ${if (version == HttpVersion.Http2) "h2" else "h1"}, ${limits.text}"
}

private fun scenarios(): List<Scenario> =
    listOf(HttpVersion.Http11, HttpVersion.Http2).flatMap { version ->
        Limits.entries.flatMap { limits ->
            listOf(
                Scenario("GET 100 B, one at a time", version, What.GetSmall, 2_000, limits),
                Scenario("GET 100 B, 100 at a time", version, What.GetSmall, 5_000, limits, parallel = 100),
                Scenario("GET 256 MiB", version, What.GetLarge, 1, limits),
            )
        } +
            listOf(
                Scenario("POST 1 MiB", version, What.PostBig, 60, Limits.Defaults, isUsual = false),
                Scenario("GET 100 B, cold TLS", version, What.ColdGet, 40, Limits.Defaults, isUsual = false),
            )
    }

/** What one call cost. */
private class Cost(
    val wallNs: Double,
    val cpuNs: Double,
    val bytes: Double,
)

private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

private fun measure(
    contender: Contender,
    scenario: Scenario,
): Cost {
    System.gc()
    val cpu = os.processCpuTime
    val bytes = threads.totalThreadAllocatedBytes
    val start = System.nanoTime()
    contender.run(scenario)
    val wall = System.nanoTime() - start
    val n = scenario.calls.toDouble()
    return Cost(wall / n, (os.processCpuTime - cpu) / n, (threads.totalThreadAllocatedBytes - bytes) / n)
}

private interface Contender {
    val name: String

    fun run(scenario: Scenario)

    fun close()
}

private const val SMALL = 100L
private const val BIG = 1L shl 20
private const val LARGE = 256L shl 20

private class Ours(
    port: Int,
    private val limits: Limits,
) : Contender {
    override val name = "ditchoom"
    private val origin = Origin.Https("127.0.0.1", port)
    private val small = Url.Https(origin, RequestTarget("/small"))
    private val large = Url.Https(origin, RequestTarget("/large"))
    private val up = Url.Https(origin, RequestTarget("/up"))
    private val owner = ConnectionScope(CoroutineScope(SupervisorJob()))

    private fun client(version: HttpVersion): HttpClient {
        val own = HttpSettings.Default.withTls(TlsConfig.Insecure).withVersions(Versions.Only(version))
        return owner.httpClient(
            when (limits) {
                Limits.Defaults -> own
                Limits.Equal -> own.withPool(own.pool.withMaxConnections(6)).withH2(own.h2.withStreamWindow(16.MiB))
            },
        )
    }

    private val h1 = client(HttpVersion.Http11)
    private val h2 = client(HttpVersion.Http2)
    private val content =
        BufferFactory.Default.allocate(BIG.bytes).also {
            while (it.hasRemaining()) it.writeByte('u'.code.toByte())
            it.resetForRead()
        }

    private suspend fun get(
        http: HttpClient,
        url: Url,
        size: Long,
    ) {
        val result =
            http.get(url) {
                var total = 0L
                body.readEach {
                    total += remaining
                    skip()
                }
                total
            }
        check(result is HttpResult.Success && result.value == size) { "$result" }
    }

    private suspend fun post(http: HttpClient) {
        val request = HttpRequest.of(Method.Post, up).withContent(HttpContent.of(Bodies.OctetStream, content))
        val result = http.send(request, Bodies.Discard)
        check(result is HttpResult.Success) { "$result" }
    }

    private suspend fun cold(version: HttpVersion) {
        val cold = client(version)
        get(cold, small, SMALL)
        cold.shutdown(Shutdown.Immediate).let { }
    }

    override fun run(scenario: Scenario) {
        val http = if (scenario.version == HttpVersion.Http2) h2 else h1
        if (scenario.parallel > 1) {
            runBlocking(Dispatchers.Default) {
                repeat(scenario.calls / scenario.parallel) {
                    List(scenario.parallel) { async { get(http, small, SMALL) } }.awaitAll()
                }
            }
            return
        }
        runBlocking {
            repeat(scenario.calls) {
                when (scenario.what) {
                    What.GetSmall -> get(http, small, SMALL)
                    What.GetLarge -> get(http, large, LARGE)
                    What.PostBig -> post(http)
                    What.ColdGet -> cold(scenario.version)
                }
            }
        }
    }

    override fun close() = runBlocking { owner.shutdown(Shutdown.Immediate) }.let { }
}

private class OkHttp(
    private val port: Int,
    private val limits: Limits,
) : Contender {
    override val name = "okhttp"
    private val trust =
        object : X509TrustManager {
            override fun checkClientTrusted(
                chain: Array<X509Certificate>,
                authType: String,
            ) = Unit

            override fun checkServerTrusted(
                chain: Array<X509Certificate>,
                authType: String,
            ) = Unit

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
    private val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), SecureRandom()) }

    private fun client(version: HttpVersion): OkHttpClient =
        OkHttpClient
            .Builder()
            .sslSocketFactory(tls.socketFactory, trust)
            .hostnameVerifier { _, _ -> true }
            // OkHttp wants HTTP/1.1 in every list that has HTTP/2; the server picks HTTP/2.
            .protocols(if (version == HttpVersion.Http2) listOf(Protocol.HTTP_2, Protocol.HTTP_1_1) else listOf(Protocol.HTTP_1_1))
            .apply { if (limits == Limits.Equal) atOnce(if (version == HttpVersion.Http2) 100 else 6) }
            .build()

    /** [calls] at once to a server, each HTTP/1.1 connection among them kept for the next. */
    private fun OkHttpClient.Builder.atOnce(calls: Int) {
        dispatcher(
            Dispatcher().apply {
                maxRequests = calls
                maxRequestsPerHost = calls
            },
        )
        connectionPool(ConnectionPool(calls, 5, TimeUnit.MINUTES))
    }

    private val h1 = client(HttpVersion.Http11)
    private val h2 = client(HttpVersion.Http2)
    private val content = ByteArray(BIG.toInt()) { 'u'.code.toByte() }
    private val small = request("/small").build()
    private val large = request("/large").build()

    private fun request(path: String): Request.Builder = Request.Builder().url("https://127.0.0.1:$port$path")

    private fun read(
        response: Response,
        size: Long,
    ) = response.use {
        val total = it.body.source().readAll(blackholeSink())
        check(it.code == 200 && total == size) { "$it: $total bytes" }
    }

    private fun close(client: OkHttpClient) {
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }

    override fun run(scenario: Scenario) {
        val http = if (scenario.version == HttpVersion.Http2) h2 else h1
        if (scenario.parallel > 1) {
            repeat(scenario.calls / scenario.parallel) { together(http, scenario.parallel) }
            return
        }
        repeat(scenario.calls) {
            when (scenario.what) {
                What.GetSmall -> read(http.newCall(small).execute(), SMALL)
                What.GetLarge -> read(http.newCall(large).execute(), LARGE)
                What.PostBig -> read(http.newCall(request("/up").post(content.toRequestBody()).build()).execute(), 2)
                What.ColdGet -> {
                    val cold = client(scenario.version)
                    read(cold.newCall(small).execute(), SMALL)
                    close(cold)
                }
            }
        }
    }

    private fun together(
        http: OkHttpClient,
        calls: Int,
    ) {
        val done = CountDownLatch(calls)
        val failed = AtomicInteger()
        val each =
            object : Callback {
                override fun onFailure(
                    call: Call,
                    e: IOException,
                ) {
                    failed.incrementAndGet()
                    done.countDown()
                }

                override fun onResponse(
                    call: Call,
                    response: Response,
                ) {
                    try {
                        read(response, SMALL)
                    } catch (_: Exception) {
                        failed.incrementAndGet()
                    } finally {
                        done.countDown()
                    }
                }
            }
        repeat(calls) { http.newCall(small).enqueue(each) }
        done.await()
        check(failed.get() == 0) { "${failed.get()} of $calls failed" }
    }

    override fun close() {
        close(h1)
        close(h2)
    }
}
