@file:OptIn(ExperimentalCoroutinesApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h2.client

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.client.count
import com.ditchoom.http.h2.H2AbuseLimits
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.http.h2.server.Http2ServerOptions
import com.ditchoom.http.h2.server.serveHttp2
import com.ditchoom.io.write
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/**
 * `connectHttp2` on a transport its caller made with the default config: 90 answers of 2 MiB that nobody reads, each stopped at its window of
 * 1 MiB. That is more than the 64 MiB a session's link holds by default, and the call beside them is answered all the same.
 */
class PausedOnATransportTest {
    @Test
    fun ninetyPausedAnswersStopNoOtherCallOfAConnectionOnACallersTransport() =
        pausedBesideACall(90, blocks = 128, block = 16 * 1024, Http2Options.Default, TransportConfig.Default)

    /**
     * An answer in 3,000 messages of 20 octets, each a DATA frame: all of it is in the call's window, and it is many times the pieces the
     * connection may have unread. It holds up its own call alone.
     */
    @Test
    fun aPausedAnswerOfManySmallMessagesStopsNoOtherCall() =
        pausedBesideACall(
            2,
            blocks = 3000,
            block = 20,
            Http2Options.Default.withSettings(
                H2Settings.Default
                    .withStreamWindow(65_535.bytes)
                    .withConnectionWindow(65_535.bytes)
                    .withMaxConcurrentStreams(3),
            ),
            TransportConfig.Default.let { it.withIo(it.io.withReadBufferSize(16.KiB)) },
        )

    private fun pausedBesideACall(
        answers: Int,
        blocks: Int,
        block: Int,
        options: Http2Options,
        clients: TransportConfig,
    ) = runTest {
        val text = "x".repeat(block)
        val size = blocks.toLong() * block
        val net = FakeNetwork(this)
        val pump = StandardTestDispatcher(testScheduler)
        val patient = H2ServerSettings.Default.withAbuse(H2AbuseLimits.Default.withWindowStallWait(1.hours))
        val served =
            Http2ServerOptions.Default
                .withDispatcher(pump)
                .withWorkers(pump)
                .withSettings(patient)
        net.host("files.test") {
            launch {
                net
                    .bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext, config = net.config()) {
                        serve {
                            ConnectionScope(backgroundScope, net.config())
                                .serveHttp2(transport(net.config()), served) {
                                    respond(ResponseHead(Status(200), HttpVersion.Http2, Fields.Empty)) {
                                        repeat(blocks) { write { writeText(text) }.let { } }
                                    }
                                }.let { }
                        }
                    }.let { }
            }
        }
        val config = net.config(clients)
        val on = net.transport(Dial("files.test", 80), ClientTls.Plaintext, config = config)
        val owner = ConnectionScope(backgroundScope, config)
        val connection =
            owner
                .connectHttp2(on, Origin.Http("files.test"), options.withDispatcher(pump))
                .fold({ it }, { throw AssertionError("$it") })
        val paused =
            List(answers) {
                connection
                    .send(get())
                    .answer()
                    .response()
                    .answer()
            }
        runCurrent()
        val beside =
            async {
                connection
                    .send(get())
                    .answer()
                    .response()
                    .answer()
                    .countAndClose()
            }
        runCurrent()
        assertTrue(beside.isCompleted, "the call stands still beside the answers nobody reads")
        assertEquals(size, beside.await())
        for (one in paused) assertEquals(size, one.countAndClose())
    }

    private suspend fun Http2Response.countAndClose(): Long = body.count().also { close() }

    private fun <T> Outcome<T, Failure>.answer(): T = fold({ it }, { throw AssertionError("$it") })

    private fun get() = RequestHead(Method.Get, RequestTarget("/"), HttpVersion.Http2, Fields.Empty)
}
