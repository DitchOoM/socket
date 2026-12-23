@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client.contract

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.ClientRig
import com.ditchoom.http.client.PoolLimits
import com.ditchoom.http.client.get
import com.ditchoom.http.client.peer
import com.ditchoom.http.client.success
import com.ditchoom.http.client.wrote
import com.ditchoom.http.h2.client.Http2Peer
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What the public client does with calls that wait for the one place it has (HTTP/1.1: its one connection, HTTP/2: its one stream): they
 * are served in the order they came, first come, first served, however many wait and however long.
 */
abstract class ClientFairnessContract(
    private val version: HttpVersion,
) {
    private val two = version == HttpVersion.Http2
    private val origin = if (two) ClientRig.A else ClientRig.PLAIN
    private val url = if (two) "https://a.test/x" else "http://plain.test/x"

    /** Four calls begin at once on a client that serves one at a time, and the server answers each as it arrives: the order they end in. */
    private suspend fun TestScope.orderOfService(): List<Int> {
        val rig = ClientRig(settings = { it.withPool(PoolLimits.Default.withMaxConnections(1)) })
        val calls: List<Deferred<HttpResult<String>>> =
            List(4) { async { rig.http.get(url, Bodies.Text) }.also { runCurrent() } }
        val answer: () -> Unit
        if (two) {
            val peer: Http2Peer = peer(rig, origin, Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1)
            answer = {
                val heads = peer.wrote(Http2Peer.HEADERS)
                assertEquals(1, heads.size, "one stream at a time")
                peer.head(heads.single().stream, end = true)
            }
        } else {
            val link = rig.link(origin)
            runCurrent()
            answer = {
                assertEquals(true, link.written().isNotEmpty(), "the next request is on the wire")
                link.feed("HTTP/1.1 200 OK\r\ncontent-length: 0\r\n\r\n")
            }
        }
        val order = ArrayList<Int>()
        repeat(4) {
            answer()
            runCurrent()
            order.addAll(calls.indices.filter { calls[it].isCompleted && it !in order })
        }
        for (c in calls) c.await().success()
        rig.cut()
        return order
    }

    @Test
    fun callsWaitingForThePlaceAreServedInTheOrderTheyCame() =
        runTest {
            assertEquals(listOf(0, 1, 2, 3), orderOfService())
        }
}

class Http11ClientFairnessTest : ClientFairnessContract(HttpVersion.Http11)

class Http2ClientFairnessTest : ClientFairnessContract(HttpVersion.Http2)
