@file:OptIn(
    com.ditchoom.http.ExperimentalHttpApi::class,
    com.ditchoom.io.ExperimentalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.benchmark

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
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
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * This library's [HttpClient] and OkHttp on the same calls to the same server, interleaved in one process, and what a call costs each: wall
 * time, this process's CPU, bytes allocated on all threads. The server is a process of its own (`server/compare-server.mjs`), so its cost is
 * in the wall time of both and in nobody's CPU or bytes.
 *
 *   ./gradlew :benchmark-jvm:httpClientCompare [-PcompareArgs="<minutes=8> [scenario filter]"]
 *
 * That is all of it: the program starts the server itself (`node` must be on the PATH) and stops it. It measures only on a quiet machine
 * ([QuietMachine]): it refuses to start on a busy one, and says at the end which rounds others disturbed.
 *
 * Every round runs each scenario with both clients, and which goes first changes with the round. A row shows the median of the rounds and, in
 * brackets, the smallest and the largest. Each client is used the way its users do: OkHttp blocks the calling thread (`execute`, or `enqueue`
 * for parallel calls, with its limit per host raised to fit them), this library suspends it. TLS trusts any certificate in both; whether a
 * cold call resumes an earlier TLS session is left to each library's default.
 */
fun main(args: Array<String>) {
    val minutes = args.getOrElse(0) { "8" }.toDouble()
    val filter = args.getOrElse(1) { "" }
    val machine = QuietMachine()
    machine.requireQuiet()
    CompareServer.start().use { server ->
        machine.watch(server.process)
        val contenders = listOf(Ours(server.port), OkHttp(server.port))
        try {
            compare(contenders, scenarios().filter { filter in it.name }, machine, (minutes * 60e9).toLong())
        } finally {
            for (c in contenders) c.close()
        }
    }
}

private fun compare(
    contenders: List<Contender>,
    scenarios: List<Scenario>,
    machine: QuietMachine,
    budgetNs: Long,
) {
    require(scenarios.isNotEmpty()) { "no scenario has that name" }
    // Warm-up: every scenario with both, twice, thrown away.
    repeat(2) { for (s in scenarios) for (c in contenders) measure(c, s) }
    val costs = scenarios.associateWith { contenders.associateWith { ArrayList<Cost>() } }
    val others = ArrayList<Double>()
    val start = System.nanoTime()
    // Rounds go in pairs, one with each order, so neither is first more often.
    while (others.isEmpty() || System.nanoTime() - start < budgetNs) {
        for (order in listOf(contenders, contenders.reversed())) {
            machine.mark()
            for (s in scenarios) for (c in order) costs.getValue(s).getValue(c).add(measure(c, s))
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
            println("%-28s %-9s wall %s us  cpu %s us  alloc %s B".format(s.name, c.name, wall, cpu, spread(all.map { it.bytes })))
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

private enum class What { GetSmall, GetBig, PostBig, ColdGet }

/** What is asked: [calls] in one measurement, [parallel] of them at a time. */
private class Scenario(
    val name: String,
    val version: HttpVersion,
    val what: What,
    val calls: Int,
    val parallel: Int = 1,
)

private fun scenarios(): List<Scenario> =
    listOf(HttpVersion.Http11 to "h1", HttpVersion.Http2 to "h2").flatMap { (version, short) ->
        listOf(
            Scenario("GET 100 B, warm, $short", version, What.GetSmall, 2_000),
            Scenario("GET 1 MiB, warm, $short", version, What.GetBig, 60),
            Scenario("POST 1 MiB, warm, $short", version, What.PostBig, 60),
            Scenario("GET 100 B, cold TLS, $short", version, What.ColdGet, 40),
        )
    } + Scenario("GET 100 B, 100 parallel, h2", HttpVersion.Http2, What.GetSmall, 5_000, parallel = 100)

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

private class Ours(
    port: Int,
) : Contender {
    override val name = "ditchoom"
    private val origin = Origin.Https("127.0.0.1", port)
    private val small = Url.Https(origin, RequestTarget("/small"))
    private val big = Url.Https(origin, RequestTarget("/big"))
    private val up = Url.Https(origin, RequestTarget("/up"))
    private val owner = ConnectionScope(CoroutineScope(SupervisorJob()))

    private fun client(version: HttpVersion): HttpClient =
        owner.httpClient(HttpSettings.Default.withTls(TlsConfig.Insecure).withVersions(Versions.Only(version)))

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
                    What.GetBig -> get(http, big, BIG)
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
            .dispatcher(
                Dispatcher().apply {
                    maxRequests = 1_000
                    maxRequestsPerHost = 1_000
                },
            ).build()

    private val h1 = client(HttpVersion.Http11)
    private val h2 = client(HttpVersion.Http2)
    private val content = ByteArray(BIG.toInt()) { 'u'.code.toByte() }
    private val small = request("/small").build()
    private val big = request("/big").build()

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
                What.GetBig -> read(http.newCall(big).execute(), BIG)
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
