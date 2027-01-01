@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.http.h2.server.Http2ServerExchange
import com.ditchoom.http.h2.server.serveHttp2
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.http.serving.withDispatcher
import com.ditchoom.http.serving.withHttp2
import com.ditchoom.http.testkit.httpClient
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/**
 * One HTTP/2 connection to this library's server on a network without delay: downloads whose blocks do not read, and other calls. `/big` has
 * two stream windows ([content]), `/exact` one, `/small` a few.
 */
internal class HeldDownloads(
    private val test: TestScope,
    h2: H2Settings,
    config: TransportConfig = TransportConfig.Default,
) {
    val window: ByteCount = h2.streamWindow
    val content: Long = 2 * window.inWholeBytes
    private val net = FakeNetwork(test)
    private val served = ConnectionScope(test.backgroundScope, net.config())
    private val pump = StandardTestDispatcher(test.testScheduler)
    private val block = "x".repeat(16 * 1024)

    init {
        // More streams than the client opens, and patience with a client that does not read: what stops a call is never the server's.
        val many =
            HttpServerOptions.Default
                .withWaits(ServerWaits.Default.withWrite(1.hours))
                .withHttp2(H2ServerSettings.Default.withMaxConcurrentStreams(1_000))
                .withDispatcher(pump)
        net.host("files.test") {
            launch {
                net
                    .bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext, config = net.config()) {
                        serve { served.serveHttp2(transport(net.config()), many) { answers() }.let { } }
                    }.let { }
            }
        }
    }

    val http: HttpClient =
        net.httpClient(
            ConnectionScope(test.backgroundScope, net.config(config)),
            HttpSettings.Default.withVersions(Versions.Only(HttpVersion.Http2)).withH2(h2),
        )

    /** The live download goes on until this is complete. */
    val liveEnds = CompletableDeferred<Unit>()
    private var dripping = 0

    /**
     * What `/drip` and `/live` send: every millisecond a whole read buffer of the live download and [DRIP] octets of ONE of the others, so
     * each drip lies in a read buffer that is otherwise the live one's.
     */
    private suspend fun Http2ServerExchange.streams(isLive: Boolean): Responded {
        val turn = if (isLive) 0 else dripping++
        return respond(ResponseHead(Status(200), HttpVersion.Http2, Fields.Empty)) {
            if (isLive) {
                while (!liveEnds.isCompleted) {
                    write { writeText(block.substring(0, LIVE)) }.let { }
                    delay(1)
                }
            } else {
                delay(turn.toLong())
                repeat((content / DRIP).toInt()) {
                    write { writeText(block.substring(0, DRIP)) }.let { }
                    delay(dripping.toLong())
                }
            }
        }
    }

    private suspend fun Http2ServerExchange.answers(): Responded {
        val path = request.head.target.toString()
        if (path == "/drip" || path == "/live") return streams(path == "/live")
        val size =
            when (path) {
                "/big" -> content
                "/exact" -> window.inWholeBytes
                else -> SMALL
            }
        return respond(ResponseHead(Status(200), HttpVersion.Http2, Fields.Empty)) {
            var left = size
            while (left > 0) {
                val now = minOf(left, block.length.toLong()).toInt()
                write { writeText(if (now == block.length) block else block.substring(0, now)) }.let { }
                left -= now
            }
        }
    }

    /** A download whose block has the answer and reads it once [reads] is complete. */
    class Held(
        val call: Deferred<HttpResult<Long>>,
        private val answer: CompletableDeferred<HttpResponse>,
        val reads: CompletableDeferred<Unit>,
    ) {
        /** Whether the call got a stream and its answer began. */
        val began: Boolean get() = answer.isCompleted && !answer.isCancelled

        suspend fun taken(): Long =
            answer
                .await()
                .download.received.inWholeBytes

        suspend fun wholeOf(size: Long) {
            reads.complete(Unit)
            assertEquals(size, assertIs<HttpResult.Success<Long>>(call.await()).value)
        }
    }

    fun holds(path: String = "/big"): Held {
        val answer = CompletableDeferred<HttpResponse>()
        val reads = CompletableDeferred<Unit>()
        val call =
            test.async {
                http.get("http://files.test$path") {
                    answer.complete(this)
                    reads.await()
                    body.count()
                }
            }
        call.invokeOnCompletion {
            answer.completeExceptionally(AssertionError("the block never ran: ${if (it == null) call.getCompleted() else it}"))
        }
        test.runCurrent()
        return Held(call, answer, reads)
    }

    /** A call that reads its answer as it comes: whole, with no time passing. */
    suspend fun completesAtOnce(
        path: String = "/small",
        size: Long = SMALL,
    ) {
        val call = test.async { http.get("http://files.test$path") { body.count() } }
        test.runCurrent()
        assertTrue(call.isCompleted, "$path stands still beside the answers nobody reads")
        assertEquals(size, assertIs<HttpResult.Success<Long>>(call.await()).value)
    }

    /** [count] downloads nobody reads hold their window each and stop no other call; read at last, each comes whole. */
    suspend fun pausedOnesStopNobody(count: Int) {
        val held = List(count) { holds() }
        assertEquals(List(count) { window.inWholeBytes }, held.map { it.taken() }, "each its window, and no more")
        completesAtOnce()
        completesAtOnce("/big", content)
        for (one in held) one.wholeOf(content)
        completesAtOnce()
    }

    companion object {
        const val SMALL = 10L
        const val DRIP = 1024
        const val LIVE = 4096
    }
}

internal suspend fun com.ditchoom.io.ReceiveStream.count(): Long {
    var read = 0L
    readEach {
        read += remaining
        skip()
    }.let { }
    return read
}

/** Stream windows of [each], and the least a connection's window can be. */
internal fun windowsOf(each: ByteCount): H2Settings = H2Settings.Default.withStreamWindow(each).withConnectionWindow(65_535.bytes)
