@file:OptIn(com.ditchoom.sansio.RecordsRealBytes::class)

package com.ditchoom.http.testkit

import com.ditchoom.http.Origin
import com.ditchoom.http.Status
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.get
import com.ditchoom.http.client.post
import com.ditchoom.sansio.RunsWhere
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.testkit.app.AppRecorded
import com.ditchoom.testkit.app.recordAppOn
import com.ditchoom.testkit.app.replayApp
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testshared.pathOf
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A recording keeps the calls that failed, which are what an app wants to see again: the replay fails them the same way, at the same time. */
@OptIn(ExperimentalCoroutinesApi::class)
class FailedCallsTests {
    private val shop = Origin.Http("api.shop.test", 8080)

    private fun TestScope.badDay(): FakeNetwork {
        val net = FakeNetwork(this)
        net.serveHttp(shop) {
            when (it.path) {
                "/cut" -> CannedAnswer.text("half of it").after(100.milliseconds).cutAfterHead()
                "/closed" -> CannedAnswer.HangsUp
                "/silent" -> CannedAnswer.Silence
                "/error" -> CannedAnswer.text("sorry", Status.InternalServerError)
                else -> CannedAnswer.text("fine").after(30.milliseconds)
            }
        }
        return net
    }

    /** What the app shows of one call: its case, with the time it took. */
    private suspend fun TestScope.shown(call: suspend () -> HttpResult<String>): String {
        val before = currentTime
        val result = withTimeoutOrNull(5.seconds) { call() }
        val says =
            when (result) {
                null -> "gave up"
                is HttpResult.Success -> "success ${result.value}"
                is HttpResult.Incomplete -> "incomplete ${result.status.code}"
                else -> "$result".substringBefore('(')
            }
        return "$says after ${currentTime - before} ms"
    }

    private suspend fun TestScope.session(http: HttpClient): List<String> =
        listOf(
            shown { http.get("$shop/fine", Bodies.Text) },
            shown { http.get("$shop/cut", Bodies.Text) },
            shown { http.post("$shop/closed", HttpContent.of(Bodies.PlainText, "order"), Bodies.Text) },
            shown { http.get("$shop/error", Bodies.Text) },
            shown { http.get("$shop/silent", Bodies.Text) },
            shown { http.get("$shop/fine", Bodies.Text) },
        )

    private val expected =
        listOf(
            "success fine after 30 ms",
            "incomplete 200 after 100 ms",
            "NoResponse after 0 ms",
            "InternalServerError after 0 ms",
            "gave up after 5000 ms",
            "success fine after 30 ms",
        )

    @Test
    fun everyWayACallFailsIsRecordedAndReplayedAsItWas() =
        runTest {
            val test = this
            val files = ScrubbedFiles()
            var seen = emptyList<String>()
            val saved =
                recordAppOn(badDay(), pathOf("bad-day.rec"), HttpPeer.Default, files = files, where = RunsWhere.Local) {
                    seen = test.session(httpClient(ConnectionScope(backgroundScope, config)))
                }
            assertEquals(expected, seen)
            assertIs<AppRecorded.Saved>(saved, "$saved")
            replayApp(recordingOf(files.written.getValue("bad-day.rec")), HttpPeer.Default) {
                assertEquals(expected, test.session(httpClient(ConnectionScope(backgroundScope, config))))
                assertAllCallsMade()
            }
        }

    /** A session of one call that got no answer at all: there is something to replay. */
    @Test
    fun aRecordingOfOnlyAFailedCallIsKept() =
        runTest {
            val test = this
            for (path in listOf("cut", "closed", "silent")) {
                val files = ScrubbedFiles()
                val saved =
                    recordAppOn(badDay(), pathOf("one.rec"), HttpPeer.Default, files = files, where = RunsWhere.Local) {
                        val http = httpClient(ConnectionScope(backgroundScope, config))
                        test.shown { http.get("$shop/$path", Bodies.Text) }.let { }
                    }
                assertIs<AppRecorded.Saved>(saved, "$path: $saved")
            }
        }
}

/** The answer this call had: a test that expects one. */
internal fun HttpExchange.answer(): RecordedHttpResponse = assertIs<RecordedHttpResponse>(response)
