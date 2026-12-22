@file:OptIn(com.ditchoom.sansio.RecordsRealBytes::class)

package com.ditchoom.http.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Method
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.get
import com.ditchoom.http.client.post
import com.ditchoom.http.client.send
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.sansio.Began
import com.ditchoom.sansio.Connections
import com.ditchoom.sansio.Origin
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.RecordedConnection
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.ReplayFact
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.testkit.app.AppReplay
import com.ditchoom.testkit.app.AppReplayFailed
import com.ditchoom.testkit.app.RealBytes
import com.ditchoom.testkit.app.replayApp
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds

/** An app on the public client: its calls recorded once against a server, then answered from the file with no network and no server. */
class ClientReplayTests {
    private val shop = "http://$SHOP_ADDRESS"

    private val canned =
        mapOf(
            "GET /orders?page=1" to Canned(body = "one", wait = 120.milliseconds),
            "POST /orders" to Canned(status = 201, body = "made"),
            "PUT /photo" to Canned(status = 200, body = "kept"),
            "GET /old" to Canned(status = 302, fields = listOf("location" to "/orders?page=1")),
        )

    /** What the app shows of its session: the same code when it is recorded and when it is replayed. */
    private suspend fun session(http: HttpClient): List<String> {
        val shown = ArrayList<String>()

        fun show(result: HttpResult<String>) =
            shown.add(if (result is HttpResult.Success) "${result.status.code} ${result.value}" else "$result".substringBefore('('))
        show(http.get("$shop/orders?page=1", Bodies.Text))
        show(http.post("$shop/orders", HttpContent.of(Bodies.text("application/json"), """{"item":"tea"}"""), Bodies.Text))
        val photo =
            HttpContent.streamed("image/raw", TransferTotal.Known(8.bytes)) {
                write { writeText("half") }.let { }
                write { writeText("rest") }.let { }
            }
        show(http.send(HttpRequest.of(Method.Put, "$shop/photo").withContent(photo), Bodies.Text))
        show(http.get("$shop/missing", Bodies.Text))
        show(
            http.get("$shop/old") {
                val text = StringBuilder("${chain.hops.size} hop, ")
                body.readEach { text.append(readString()) }
                text.toString()
            },
        )
        return shown
    }

    private val expected = listOf("200 one", "201 made", "200 kept", "NotFound", "200 1 hop, one")

    private suspend fun TestScope.recorded(): PlatformBuffer {
        val net: FakeNetwork = cannedNetwork(canned)
        val recorder = Recorder(4.MiB, WhenFull.Stop)
        val http = net.httpClient(ConnectionScope(backgroundScope, net.config()), HttpSettings.Default.withReplay(recorder, SentBytes.Keep))
        assertEquals(expected, session(http))
        http.shutdown(Shutdown.Immediate).let { }
        val recording = recorder.recording()
        val sessions = LinkedHashSet<String>()
        for (r in recording.all) (r.fact as? ReplayFact)?.let { sessions += it.at.name }
        val connections =
            Connections.of(sessions.map { RecordedConnection(Where.Session(it), "http1-client/1", Origin.At(SHOP_ADDRESS)) })
        val file = recording.encode(BufferFactory.managed(), connections, Began.At(1_700_000_000_000), RealBytesOnCi.Allow)
        recorder.release()
        return file
    }

    private fun AppReplay.client(): HttpClient = httpClient(ConnectionScope(backgroundScope, config))

    @Test
    fun aRecordedSessionOfThePublicClientIsReplayedWithoutANetwork() =
        runTest {
            val file = recorded()
            replayApp(recordingOf(file), HttpPeer.Default, realBytes = RealBytes.Allow) {
                val before = currentTime
                val http = client()
                assertEquals(expected, session(http))
                http.shutdown(Shutdown.Immediate).let { }
                assertEquals(240L, currentTime - before, "each answer after its recorded time")
                assertAllCallsMade()
            }
        }

    @Test
    fun aCallTheRecordingDoesNotHoldFailsTheTest() =
        runTest {
            val file = recorded()
            assertFailsWith<AppReplayFailed> {
                replayApp(recordingOf(file), HttpPeer.Default, realBytes = RealBytes.Allow) {
                    val http = client()
                    try {
                        assertIs<HttpResult<String>>(http.get("$shop/orders?page=9", Bodies.Text))
                    } finally {
                        http.shutdown(Shutdown.Immediate).let { }
                    }
                }
            }
        }
}
