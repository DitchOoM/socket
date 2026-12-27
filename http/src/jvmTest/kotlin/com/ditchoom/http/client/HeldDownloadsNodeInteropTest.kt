package com.ditchoom.http.client

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.io.readEach
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** Paused downloads beside other calls, on one connection to Node's own HTTP/2 server on loopback. Skipped, by name, where `node` is not on the path. */
class HeldDownloadsNodeInteropTest {
    private val servers = ArrayList<Process>()

    private fun nodeFound(): Boolean =
        try {
            val probe = ProcessBuilder("node", "--version").redirectErrorStream(true).start()
            probe.waitFor(10, TimeUnit.SECONDS) && probe.exitValue() == 0
        } catch (_: java.io.IOException) {
            false
        }

    /** Answers `/big` with [BIG] bytes and anything else with "small". */
    private fun serve(): Int {
        assumeTrue("node is not on the path", nodeFound())
        val script =
            """
            const http2 = require('http2');
            const big = Buffer.alloc($BIG, 120);
            const srv = http2.createServer({ maxSessionMemory: 1000 });
            srv.on('stream', (stream, headers) => {
              stream.on('error', () => {});
              stream.respond({ ':status': 200 });
              stream.end(headers[':path'] === '/big' ? big : 'small');
            });
            srv.listen(0, '127.0.0.1', () => console.log(srv.address().port));
            """.trimIndent()
        val process = ProcessBuilder("node", "-e", script).redirectErrorStream(true).start()
        servers.add(process)
        return process.inputStream
            .bufferedReader()
            .readLine()
            .trim()
            .toInt()
    }

    @AfterTest
    fun stop() {
        for (server in servers) {
            server.destroy()
            server.waitFor(10, TimeUnit.SECONDS)
        }
    }

    private suspend fun HttpResponse.count(): Int {
        var read = 0
        body
            .readEach {
                read += remaining
                skip()
            }.let { }
        return read
    }

    @Test
    fun aCallBesideFortyPausedDownloadsIsAnsweredAndEachOfThemComesWhole() =
        runBlocking {
            val at = "http://127.0.0.1:${serve()}"
            withTimeout(60.seconds) {
                connectionScope(TransportConfig.Default) {
                    val http = httpClient(HttpSettings.Default.withVersions(Versions.Only(HttpVersion.Http2)))
                    val reads = CompletableDeferred<Unit>()
                    val began = List(PAUSED) { CompletableDeferred<Unit>() }
                    val paused =
                        began.map { one ->
                            async {
                                http.get("$at/big") {
                                    one.complete(Unit)
                                    reads.await()
                                    count()
                                }
                            }.also { call -> call.invokeOnCompletion { one.completeExceptionally(AssertionError("no answer")) } }
                        }
                    began.awaitAll()
                    repeat(3) { assertEquals(5, assertIs<HttpResult.Success<Int>>(http.get("$at/small") { count() }).value) }
                    assertEquals(BIG, assertIs<HttpResult.Success<Int>>(http.get("$at/big") { count() }).value)
                    reads.complete(Unit)
                    for (one in paused) assertEquals(BIG, assertIs<HttpResult.Success<Int>>(one.await()).value)
                }
            }
        }

    private companion object {
        const val PAUSED = 40
        const val BIG = 2 shl 20
    }
}
