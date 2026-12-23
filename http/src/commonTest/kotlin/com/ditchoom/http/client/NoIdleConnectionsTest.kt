@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.http.h2.client.Http2Peer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** `withIdleFor(0)`: a connection carries the call it was dialled for, and is not kept after it. */
class NoIdleConnectionsTest {
    private fun rig() = ClientRig(settings = { it.withPool(PoolLimits.Default.withIdleFor(Duration.ZERO)) })

    private fun TestScope.call(
        rig: ClientRig,
        url: String,
    ) = async { rig.http.get(url, Bodies.Text) }.also { runCurrent() }

    @Test
    fun anHttp2ConnectionCarriesItsCallAndSaysGoodbye() =
        runTest {
            val rig = rig()
            repeat(2) { round ->
                val call = call(rig, "https://a.test/x")
                val peer = peer(rig, A)
                assertEquals(1, peer.wrote(Http2Peer.HEADERS).size, "the call goes on the connection dialled for it")
                peer.head(1, end = true)
                runCurrent()
                call.await().success()
                assertEquals(1, peer.wrote(Http2Peer.GOAWAY).size, "and nothing is kept")
                assertEquals(round + 1, rig.net(A).dials)
            }
            rig.cut()
        }

    @Test
    fun anHttp2ConnectionNobodyCameForIsClosedToo() =
        runTest {
            val rig = rig()
            val call = call(rig, "https://a.test/x")
            call.cancel()
            runCurrent()
            val peer = peer(rig, A)
            pass(rig, 1.seconds)
            assertEquals(1, peer.wrote(Http2Peer.GOAWAY).size)
            rig.cut()
        }

    @Test
    fun anHttp11ConnectionCarriesItsCallWhetherItWasDialledForItOrPickedByTheServer() =
        runTest {
            for ((url, origin) in listOf("$PLAIN/x" to PLAIN, "https://a.test/x" to A)) {
                val rig = rig()
                rig.servers[A] = Server.Http11
                repeat(2) { round ->
                    val call = call(rig, url)
                    val link = rig.link(origin)
                    runCurrent()
                    link.flush()
                    assertTrue(link.written().startsWith("GET /x HTTP/1.1"), "$origin: the call goes on the connection dialled for it")
                    link.feed("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
                    runCurrent()
                    call.await().success()
                    assertEquals(round + 1, rig.net(origin).dials, "$origin")
                }
                rig.cut()
            }
        }
}
