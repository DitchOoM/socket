package com.ditchoom.http.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldNames
import com.ditchoom.http.Origin
import com.ditchoom.http.Status
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.delete
import com.ditchoom.http.client.get
import com.ditchoom.http.client.post
import com.ditchoom.http.textOr
import com.ditchoom.io.write
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** A test's own HTTP server: every outcome an app has to handle can be made with it, on the test's clock. */
@OptIn(ExperimentalCoroutinesApi::class)
class HttpFakeServerTests {
    private val shop = Origin.Https("api.shop.test")

    private fun TestScope.shop(answer: (RecordedHttpRequest) -> CannedAnswer): Pair<HttpClient, CannedServer> {
        val net = FakeNetwork(this)
        val server = net.serveHttp(shop, answer)
        return net.httpClient(ConnectionScope(backgroundScope, net.config())) to server
    }

    @Test
    fun anAnswerIsWhatTheTestSaysAndTheRequestIsSeenAsItCame() =
        runTest {
            val (http, server) =
                shop {
                    when (it.line()) {
                        "GET /items?page=2" ->
                            CannedAnswer
                                .text(
                                    "[]",
                                    contentType = "application/json",
                                ).withField(FieldNames.ETag, "\"v2\"")
                        "POST /items" -> CannedAnswer.text("made", Status.Created)
                        "DELETE /items/1" -> CannedAnswer.of(Status.NoContent)
                        else -> CannedAnswer.of(Status.NotFound)
                    }
                }
            val kept = http.get("$shop/items?page=2") { head.toHead(BufferFactory.managed()) }
            val head = assertIs<HttpResult.Success<com.ditchoom.http.ResponseHead>>(kept).value
            assertEquals("application/json", head.fields.textOr(FieldNames.ContentType, ""))
            assertEquals("\"v2\"", head.fields.textOr(FieldNames.ETag, ""))
            assertEquals("no such field", head.fields.textOr(FieldNames.Location, "no such field"))
            val made = assertIs<HttpResult.Success<String>>(http.post("$shop/items", HttpContent.of(Bodies.PlainText, "tea"), Bodies.Text))
            assertEquals("made" to Status.Created, made.value to made.status)
            assertEquals(Status.NoContent, assertIs<HttpResult.Success<Unit>>(http.delete("$shop/items/1", Bodies.Discard)).status)
            assertIs<HttpResult.ClientError.NotFound>(http.get("$shop/nowhere", Bodies.Text))
            assertEquals(listOf("GET /items?page=2", "POST /items", "DELETE /items/1", "GET /nowhere"), server.requests.map { it.line() })
            assertEquals("tea", assertIs<HttpBody.Held>(server.requests[1].body).text())
        }

    // The network knows a host by its name without the root's dot (the dial asks `certificateHost`), so a server for `a.test.` is found by a call to it.
    @Test
    fun aServerForAnAbsoluteNameIsFoundByACallToIt() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.serveHttp(Origin.Https("api.shop.test.")) { CannedAnswer.text("here") }
            val http = net.httpClient(ConnectionScope(backgroundScope, net.config()))
            assertEquals("here", assertIs<HttpResult.Success<String>>(http.get("https://api.shop.test./a", Bodies.Text)).value)
            assertEquals("here", assertIs<HttpResult.Success<String>>(http.get("https://api.shop.test/b", Bodies.Text)).value)
            assertEquals(listOf("GET /a", "GET /b"), server.requests.map { it.line() })
        }

    @Test
    fun contentWrittenWhileTheCallRunsComesWhole() =
        runTest {
            val (http, server) = shop { CannedAnswer.of(Status.Ok) }
            val content =
                HttpContent.streamed("text/plain", TransferTotal.Unknown) {
                    for (word in listOf("one ", "two ", "three")) write { writeText(word) }.let { }
                }
            assertIs<HttpResult.Success<Unit>>(http.post("$shop/notes", content, Bodies.Discard))
            assertEquals("one two three", assertIs<HttpBody.Held>(server.requests.single().body).text())
        }

    @Test
    fun aSlowASilentAndABrokenServerAreOneWordEach() =
        runTest {
            val (http, _) =
                shop {
                    when (it.path) {
                        "/slow" -> CannedAnswer.text("late").after(3.seconds)
                        "/silent" -> CannedAnswer.Silence
                        "/gone" -> CannedAnswer.HangsUp
                        else -> CannedAnswer.text("half of it").cutAfterHead()
                    }
                }
            assertEquals("late", assertIs<HttpResult.Success<String>>(http.get("$shop/slow", Bodies.Text)).value)
            assertEquals(3_000, currentTime)
            assertFailsWith<TimeoutCancellationException> { withTimeout(5.seconds) { http.get("$shop/silent", Bodies.Text) } }.let { }
            assertEquals(8_000, currentTime)
            assertIs<HttpResult.NoResponse>(http.post("$shop/gone", HttpContent.None, Bodies.Text))
            val cut = assertIs<HttpResult.Incomplete>(http.get("$shop/cut", Bodies.Text))
            assertEquals(Status.Ok, cut.status)
        }

    private val events =
        arrayOf(
            CannedAnswer.Piece("data: 1\n\n"),
            CannedAnswer.Piece("data: 2\n\n", 2.seconds),
            CannedAnswer.Piece("data: 3\n\n", 3.seconds),
        )

    /** What an app with a stream of events tests: the pieces come with their pauses, on the test's clock, and the call ends when the last one has. */
    @Test
    fun aStreamComesInPiecesWithItsPausesOnTheTestsClock() =
        runTest {
            val (http, _) = shop { CannedAnswer.of(Status.Ok).withField(FieldNames.ContentType, "text/event-stream").streamed(*events) }
            assertEquals(
                "data: 1\n\ndata: 2\n\ndata: 3\n\n",
                assertIs<HttpResult.Success<String>>(http.get("$shop/events", Bodies.Text)).value,
            )
            assertEquals(5_000, currentTime)
        }

    /** A download that breaks in the middle: the call is `Incomplete` with the pieces that came, when the second one did. */
    @Test
    fun aDownloadThatBreaksInTheMiddleIsIncompleteWithWhatCame() =
        runTest {
            val (http, _) =
                shop {
                    CannedAnswer
                        .of(Status.Ok)
                        .after(1.seconds)
                        .streamed(*events)
                        .cutAfterPieces(2)
                }
            val cut = assertIs<HttpResult.Incomplete>(http.get("$shop/events", Bodies.Text))
            assertEquals(Status.Ok, cut.status)
            assertEquals(18.bytes, cut.received)
            assertEquals(3_000, currentTime)
        }
}
