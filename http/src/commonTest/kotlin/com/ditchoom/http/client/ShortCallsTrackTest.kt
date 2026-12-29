@file:OptIn(ExperimentalCoroutinesApi::class, com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.api.HttpResult
import com.ditchoom.tcp.Reach
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** The short calls take a [CallTracking] as `send` does: each one is told of its call, and a call that is told of is the one that ran. */
class ShortCallsTrackTest {
    private fun told(call: suspend (HttpClient, String, CallTracking) -> Any) =
        runTest {
            val net = FakeNetwork(this)
            net.noAnswer("dark.test")
            connectionScope(net.config()) {
                val http = httpClientOn(HttpSettings.Default.withConnect(ConnectLimit.After.of(1.seconds)), Reach.Through(net))
                val seen = LinkedHashSet<CallProgress>()
                val answer = call(http, "http://dark.test/x", CallTracking.Default.onState { call, _ -> seen.add(call).let { } })
                assertEquals(1, seen.size, "the call was told of")
                assertIs<HttpResult.NotSent>(answer)
            }
        }

    @Test
    fun getWithADecoderIsTold() = told { http, url, track -> http.get(url, Bodies.Text, track) }

    @Test
    fun getWithABlockIsTold() = told { http, url, track -> http.get(url, track) { 1 } }

    @Test
    fun postWithADecoderIsTold() = told { http, url, track -> http.post(url, HttpContent.of(Bodies.PlainText, "x"), Bodies.Text, track) }

    @Test
    fun deleteWithADecoderIsTold() = told { http, url, track -> http.delete(url, Bodies.Text, track) }

    @Test
    fun headWithABlockIsTold() = told { http, url, track -> http.head(url, track) { 1 } }
}
