@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.testkit

import com.ditchoom.buffer.managed
import com.ditchoom.http.Origin
import com.ditchoom.http.client.http
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.tcp.ClientTls
import com.ditchoom.testkit.app.RealBytes
import com.ditchoom.testkit.app.replayApp
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class Http2FileTests {
    private val origin = Origin.Http("h2.shop.test", 8443)

    @Test
    fun anHttp2FileDecodesIntoItsExchanges() {
        val file = recordedHttp2File()
        val read =
            assertIs<ReadBack.Replayable>(
                RecordingFile.read(
                    file,
                    com.ditchoom.buffer.BufferFactory
                        .managed(),
                ),
            )
        val exchanges = HttpExchanges.of(read).all
        assertEquals(listOf("GET /items/7", "GET /items/8"), exchanges.map { it.request.line() })
        assertEquals(listOf(H2_ADDRESS, H2_ADDRESS), exchanges.map { it.request.authority })
        assertEquals(listOf(200, 200), exchanges.map { it.answer().status })
        assertEquals(listOf("hello", "world"), exchanges.map { (it.answer().body as HttpBody.Held).text() })
        assertEquals(listOf(HttpField("x-note", "hi")), exchanges[0].answer().fields.filter { it.name == "x-note" })
        read.release()
    }

    @Test
    fun anHttp2FileIsServedToTheAppsOwnClient() =
        runTest {
            val file = recordedHttp2File()
            replayApp(recordingOf(file), HttpPeer.Default, realBytes = RealBytes.Allow) {
                val owner = ConnectionScope(backgroundScope, config)
                val shop = Shop(owner.http(transport(origin.dial, ClientTls.Plaintext), origin))
                assertEquals("world", shop.get("/items/8").fold({ it }, { error("$it") }))
                assertEquals("hello", shop.get("/items/7").fold({ it }, { error("$it") }))
                assertEquals(emptyList(), calls.unmade)
            }
        }
}
