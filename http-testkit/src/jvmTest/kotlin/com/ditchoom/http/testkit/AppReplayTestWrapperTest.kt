package com.ditchoom.http.testkit

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.http.client.http
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.tcp.ClientTls
import com.ditchoom.testkit.app.RealBytes
import com.ditchoom.testkit.app.appReplayTest
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** `appReplayTest` itself, the one-call form a test file uses (JVM: a test result there is a plain return, so a file can be recorded first). */
class AppReplayTestWrapperTest {
    @Test
    fun appReplayTestRunsTheAppOnTheFile() {
        lateinit var file: PlatformBuffer
        runTest { file = recordShop(mapOf("GET /orders?page=1" to Canned(body = "one"))) { it.orders(1) } }
        appReplayTest(recordingOf(file), HttpPeer.Default, realBytes = RealBytes.Allow) {
            val owner = com.ditchoom.transport.ConnectionScope(backgroundScope, config)
            val http = owner.http(transport(ShopOrigin.dial, ClientTls.Plaintext), ShopOrigin)
            assertEquals("one", Shop(http).orders(1).fold({ it }, { error("failed $it") }))
        }
    }
}
