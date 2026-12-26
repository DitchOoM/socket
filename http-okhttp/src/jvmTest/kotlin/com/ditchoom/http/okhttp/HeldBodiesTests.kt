package com.ditchoom.http.okhttp

import mockwebserver3.MockResponse
import okhttp3.Response
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Answers the app has not read are held, not cut: six of them fill the pool of an origin. A seventh call waits for a place in the pool for as
 * long as its `callTimeout` allows, and then ends as OkHttp's does. That held answers are read whole after longer than the client's
 * `readTimeout` is proved in virtual time by `SixHeldBodiesTest` in `:http`, not here by waiting.
 */
class HeldBodiesTests {
    private val rig = Http1Rig()

    @AfterTest
    fun end() = rig.close()

    private val size = 8 shl 20

    private val server =
        rig.mock {
            if (it.url.encodedPath == "/last") {
                MockResponse.Builder().body("last").build()
            } else {
                MockResponse.Builder().body(okio.Buffer().write(ByteArray(size))).build()
            }
        }

    private fun open(
        client: okhttp3.OkHttpClient,
        path: String,
    ): Response = client.newCall(get(server.url(path).toString())).execute()

    @Test
    fun aSeventhCallWaitsForAPlaceNoLongerThanItsCallTimeout() {
        val client = http1().over(rig.http)
        val held = (1..6).map { open(client, "/$it") }
        val thrown =
            assertFailsWith<InterruptedIOException> {
                // Only this call has a limit: the six that hold the pool have none, however long the first connections take.
                client
                    .newCall(get(server.url("/last").toString()))
                    .apply { timeout().timeout(1, TimeUnit.SECONDS) }
                    .execute()
                    .close()
            }
        assertEquals("timeout", thrown.message)
        held.forEach { it.close() }
    }
}
