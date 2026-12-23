@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.sansio.testkit.MachineHarness
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * HTTP_1_1_REQUIRED (RFC 9113 section 7): "the endpoint requires that HTTP/1.1 be used instead of HTTP/2". However the server says it, on
 * the stream or for the connection, before the request or after it, the call goes on over HTTP/1.1, and so do the origin's next ones.
 */
class Http11RequiredTest {
    private val url = "https://a.test/x"

    private fun TestScope.call(
        rig: ClientRig,
        method: Method = Method.Get,
    ): Deferred<HttpResult<String>> = async { rig.http.send(HttpRequest.of(method, url), Bodies.Text) }.also { runCurrent() }

    private suspend fun TestScope.answeredOverHttp11(
        rig: ClientRig,
        call: Deferred<HttpResult<String>>,
        dials: Int,
    ) {
        val link = rig.link(A)
        runCurrent()
        assertEquals(dials, rig.net(A).dials)
        link.flush()
        assertTrue(link.written().startsWith("GET /x HTTP/1.1\r\n"), "the request is said again, in HTTP/1.1")
        link.feed("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
        runCurrent()
        assertEquals("ok", call.await().success())
        val next = call(rig)
        assertTrue(link.written().startsWith("GET /x HTTP/1.1\r\n"), "the origin is known to want HTTP/1.1")
        link.feed("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
        runCurrent()
        next.await().success()
        assertEquals(dials, rig.net(A).dials)
        rig.cut()
    }

    @Test
    fun saidByAResetOfTheStream() =
        runTest {
            val rig = ClientRig()
            val call = call(rig)
            peer(rig, A).rst(1, Http2Peer.HTTP_1_1_REQUIRED)
            runCurrent()
            answeredOverHttp11(rig, call, dials = 2)
        }

    @Test
    fun saidByAGoAwayBelowTheStream() =
        runTest {
            val rig = ClientRig()
            val call = call(rig)
            peer(rig, A).goAway(lastStream = 0, code = Http2Peer.HTTP_1_1_REQUIRED)
            runCurrent()
            answeredOverHttp11(rig, call, dials = 2)
        }

    @Test
    fun saidByAGoAwayWhileTheCallWaitsForAStream() =
        runTest {
            val rig = ClientRig()
            val first = call(rig)
            val second = call(rig)
            val peer = peer(rig, A, Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1)
            peer.head(1)
            peer.goAway(lastStream = 1, code = Http2Peer.HTTP_1_1_REQUIRED)
            peer.data(1, "", end = true)
            runCurrent()
            first.await().success()
            answeredOverHttp11(rig, second, dials = 2)
        }

    @Test
    fun saidByAGoAwayBeforeAnyRequest() =
        runTest {
            val rig = ClientRig()
            val first = call(rig)
            val peer = peer(rig, A)
            peer.head(1, end = true)
            runCurrent()
            first.await().success()
            peer.goAway(lastStream = 1, code = Http2Peer.HTTP_1_1_REQUIRED)
            runCurrent()
            answeredOverHttp11(rig, call(rig), dials = 2)
        }

    @Test
    fun aCallThatMayOnlyUseHttp2IsNotAnsweredInAnotherVersion() =
        runTest {
            val rig = ClientRig(settings = { it.withVersions(Versions.Only(HttpVersion.Http2)) })
            val call = call(rig)
            peer(rig, A).goAway(lastStream = 0, code = Http2Peer.HTTP_1_1_REQUIRED)
            runCurrent()
            // The one retry, which hears the same.
            peer(rig, A).goAway(lastStream = 0, code = Http2Peer.HTTP_1_1_REQUIRED)
            runCurrent()
            assertIs<HttpResult.NotSent>(call.await())
            rig.cut()
        }

    private val post = HttpRequest.of(Method.Post, url).withContent(HttpContent.of(Bodies.PlainText, "pay 100"))

    /** The GOAWAY's last stream is the POST's own: the server may have acted on it (RFC 9113 section 6.8). */
    @Test
    fun aPostTheGoAwayDoesNotDisownIsNotSaidAgainHoweverTheConnectionEnds() {
        for (ends in listOf<(Http2Peer, MachineHarness) -> Unit>({ peer, _ -> peer.finish() }, { _, link -> link.lose() })) {
            runTest {
                val rig = ClientRig()
                val call = async { rig.http.send(post, Bodies.Text) }
                runCurrent()
                val link = rig.link(A)
                val peer = Http2Peer(link).also { it.hello() }
                runCurrent()
                peer.goAway(lastStream = 1, code = Http2Peer.HTTP_1_1_REQUIRED)
                runCurrent()
                ends(peer, link)
                runCurrent()
                assertIs<HttpResult.NoResponse>(call.await())
                assertEquals(1, rig.net(A).dials)
                rig.cut()
            }
        }
    }

    /** On the stream itself the code says that the request was not served: a POST goes again too, as in browsers. */
    @Test
    fun aPostWhoseStreamIsResetWithItIsSaidAgainOverHttp11() =
        runTest {
            val rig = ClientRig()
            val call = async { rig.http.send(post, Bodies.Text) }
            runCurrent()
            peer(rig, A).rst(1, Http2Peer.HTTP_1_1_REQUIRED)
            runCurrent()
            val link = rig.link(A)
            runCurrent()
            link.flush()
            val said = link.written()
            assertTrue(said.startsWith("POST /x HTTP/1.1\r\n") && said.endsWith("pay 100"), said)
            link.feed("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
            runCurrent()
            call.await().success()
            rig.cut()
        }

    @Test
    fun aGetWhoseHeadCameIsNotSaidAgain() =
        runTest {
            val rig = ClientRig()
            val call = call(rig)
            val peer = peer(rig, A)
            peer.head(1)
            peer.goAway(lastStream = 1, code = Http2Peer.HTTP_1_1_REQUIRED)
            runCurrent()
            peer.finish()
            runCurrent()
            assertTrue(call.await() !is HttpResult.Success)
            assertEquals(1, rig.net(A).dials)
            rig.cut()
        }
}
