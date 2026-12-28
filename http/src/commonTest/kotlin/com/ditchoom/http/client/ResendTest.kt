@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.MiB
import com.ditchoom.http.HttpClients
import com.ditchoom.http.Method
import com.ditchoom.http.RequestResent
import com.ditchoom.http.Url
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Observation
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * What the client does with a request whose connection ended under it, in both versions and in a forced order: the request is on the wire, then
 * the server's end comes. A GET, HEAD or OPTIONS without content on a connection that had answered before is sent once more, on a new
 * connection; everything else is `NoResponse`, because the server may have acted.
 */
class ResendTest {
    /** One version's server as these rows need it. */
    private class Peer(
        val rig: ClientRig,
        val two: Boolean,
        private val test: TestScope,
    ) {
        val origin = if (two) A else PLAIN
        val url = Url("$origin/x")
        private var next = 1

        fun link(): MachineHarness {
            next = 1
            val link = rig.link(origin)
            if (two) Http2Peer(link).hello()
            test.runCurrent()
            return link
        }

        fun answer(
            link: MachineHarness,
            status: Int = 200,
        ) {
            if (two) Http2Peer(link).head(next, status, end = true) else link.feed("HTTP/1.1 $status X\r\ncontent-length: 0\r\n\r\n")
            next += 2
            test.runCurrent()
        }

        fun interim(link: MachineHarness) = if (two) Http2Peer(link).interim(next, 103) else link.feed("HTTP/1.1 103 Early Hints\r\n\r\n")
    }

    private val recorder = Recorder(1.MiB, WhenFull.DropOldest)

    /** Every resend told so far, in both versions. */
    private fun told(): List<RequestResent> = recorder.recording().of(HttpClients).map { assertIs<RequestResent>(it.fact) }

    private fun rows(run: suspend TestScope.(Peer) -> Unit) =
        runTest {
            for (two in listOf(false, true)) {
                val rig =
                    ClientRig(
                        Watch.of(
                            listOf(Observation.Kept(AllLayers.Debug, recorder)),
                            DrainStart { error("nothing is delivered live") },
                            VirtualClock(),
                        ),
                    )
                run(Peer(rig, two, this))
                rig.cut()
            }
        }

    /** A connection that has answered one call. */
    private suspend fun TestScope.warm(peer: Peer): MachineHarness {
        val first = async { peer.rig.http.get(peer.url, Bodies.Discard) }
        runCurrent()
        val link = peer.link()
        peer.answer(link)
        first.await().success()
        return link
    }

    @Test
    fun aSafeRequestOnAReusedConnectionThatEndsUnansweredIsSentOnceMoreOnANewOneAndTheObserverIsTold() =
        rows { peer ->
            for (method in listOf(Method.Get, Method.Head, Method.Options)) {
                val old = warm(peer)
                val dials = peer.rig.net(peer.origin).dials
                val before = told().size
                val call = async { peer.rig.http.send(HttpRequest.of(method, peer.url), Bodies.Discard) }
                runCurrent()
                old.end(End.PeerReset(EndCode.None))
                runCurrent()
                assertEquals(dials + 1, peer.rig.net(peer.origin).dials, "$method, http2=${peer.two}")
                val fresh = peer.link()
                peer.answer(fresh, 204)
                assertEquals(204, assertIs<HttpResult.Success<Unit>>(call.await()).status.code)
                val now = told()
                assertEquals(before + 1, now.size)
                assertEquals(method, now.last().method)
                fresh.lose()
                runCurrent()
            }
        }

    /** What a link calls its own end (a TLS engine that answered the server's close) is no choice of the caller, who still waits. */
    @Test
    fun aConnectionThatCallsItsEndItsOwnIsGotOverTheSameWay() =
        rows { peer ->
            for (end in listOf(End.WeFinished, End.WeClosed(EndCode.None), End.WeReset(EndCode.None))) {
                val old = warm(peer)
                val call = async { peer.rig.http.get(peer.url, Bodies.Discard) }
                runCurrent()
                old.end(end)
                runCurrent()
                val fresh = peer.link()
                peer.answer(fresh)
                call.await().success()
                fresh.lose()
                runCurrent()
            }
        }

    @Test
    fun aRequestThatSaysNeverIsSentOnceWhateverTheClientsSettings() =
        rows { peer ->
            val old = warm(peer)
            val dials = peer.rig.net(peer.origin).dials
            val call = async { peer.rig.http.send(HttpRequest.of(Method.Get, peer.url).withResend(Resend.Never), Bodies.Discard) }
            runCurrent()
            old.end(End.PeerReset(EndCode.None))
            runCurrent()
            assertIs<HttpResult.NoResponse>(call.await())
            assertEquals(dials, peer.rig.net(peer.origin).dials, "http2=${peer.two}")
            assertEquals(0, told().size)
        }

    @Test
    fun itIsSentOnceMoreAndNoMore() =
        rows { peer ->
            val old = warm(peer)
            val call = async { peer.rig.http.get(peer.url, Bodies.Discard) }
            runCurrent()
            old.lose()
            runCurrent()
            peer.link().lose()
            runCurrent()
            assertIs<HttpResult.NoResponse>(call.await())
            assertEquals(2, peer.rig.net(peer.origin).dials)
        }

    @Test
    fun onANewConnectionItIsNeverSentAgain() =
        rows { peer ->
            val call = async { peer.rig.http.get(peer.url, Bodies.Discard) }
            runCurrent()
            peer.link().lose()
            runCurrent()
            assertIs<HttpResult.NoResponse>(call.await())
            assertEquals(1, peer.rig.net(peer.origin).dials)
        }

    @Test
    fun aRequestThatMayHaveChangedSomethingIsNeverSentAgain() =
        rows { peer ->
            val whole = HttpContent.of(Bodies.PlainText, "x")
            val requests =
                listOf(
                    HttpRequest.of(Method.Post, peer.url).withContent(whole),
                    HttpRequest.of(Method.Put, peer.url).withContent(whole),
                    HttpRequest.of(Method.Delete, peer.url),
                    HttpRequest.of(Method.Get, peer.url).withContent(whole),
                )
            for (request in requests) {
                val old = warm(peer)
                val dials = peer.rig.net(peer.origin).dials
                val call = async { peer.rig.http.send(request, Bodies.Discard) }
                runCurrent()
                old.lose()
                runCurrent()
                assertIs<HttpResult.NoResponse>(call.await(), "$request, http2=${peer.two}")
                assertEquals(dials, peer.rig.net(peer.origin).dials)
            }
        }

    @Test
    fun oneByteOfAResponseIsEnoughNotToSendItAgain() =
        rows { peer ->
            val old = warm(peer)
            val call = async { peer.rig.http.get(peer.url, Bodies.Discard) }
            runCurrent()
            if (peer.two) peer.interim(old) else old.feed("H")
            old.lose()
            runCurrent()
            assertIs<HttpResult.NoResponse>(call.await())
            assertEquals(1, peer.rig.net(peer.origin).dials)
        }

    @Test
    fun anInterimHeadIsAResponseToo() =
        rows { peer ->
            val old = warm(peer)
            val call = async { peer.rig.http.get(peer.url, Bodies.Discard) }
            runCurrent()
            peer.interim(old)
            old.lose()
            runCurrent()
            assertIs<HttpResult.NoResponse>(call.await())
            assertEquals(1, peer.rig.net(peer.origin).dials)
        }

    @Test
    fun aResetOfTheOneStreamIsAnAnswerOfTheServerAndNotSentAgain() =
        runTest {
            val rig = ClientRig()
            val peer = Peer(rig, two = true, this)
            val old = warm(peer)
            val call = async { rig.http.get(peer.url, Bodies.Discard) }
            runCurrent()
            Http2Peer(old).rst(3, Http2Peer.INTERNAL_ERROR)
            runCurrent()
            assertIs<HttpResult.NoResponse>(call.await())
            assertEquals(1, rig.net(A).dials)
            rig.cut()
        }

    @Test
    fun aCallerThatLeftIsNotServedAgain() =
        rows { peer ->
            val old = warm(peer)
            val gone = CompletableDeferred<Unit>()
            val call =
                async {
                    peer.rig.http
                        .get(peer.url, Bodies.Discard)
                        .also { gone.complete(Unit) }
                }
            runCurrent()
            call.cancel()
            runCurrent()
            if (!old.isEnded) old.lose()
            runCurrent()
            assertEquals(1, peer.rig.net(peer.origin).dials)
        }

    @Test
    fun aClientToldNeverToSendAgainDoesNot() =
        runTest {
            val rig = ClientRig { it.withResend(Resend.Never) }
            for (two in listOf(false, true)) {
                val peer = Peer(rig, two, this)
                val old = warm(peer)
                val call = async { rig.http.get(peer.url, Bodies.Discard) }
                runCurrent()
                old.lose()
                runCurrent()
                assertIs<HttpResult.NoResponse>(call.await())
                assertEquals(1, rig.net(peer.origin).dials)
            }
            rig.cut()
        }

    @Test
    fun aMisdirectedRequestIsSentOnceMoreOnAnotherConnectionWhateverItsMethod() =
        rows { peer ->
            val content = HttpContent.of(Bodies.PlainText, "x")
            val call = async { peer.rig.http.post(peer.url, content, Bodies.Discard) }
            runCurrent()
            peer.answer(peer.link(), 421)
            assertEquals(2, peer.rig.net(peer.origin).dials, "http2=${peer.two}")
            peer.answer(peer.link(), 201)
            assertEquals(201, assertIs<HttpResult.Success<Unit>>(call.await()).status.code)

            // And no more than once.
            val again = async { peer.rig.http.post(peer.url, content, Bodies.Discard) }
            runCurrent()
            assertEquals(2, peer.rig.net(peer.origin).dials, "the new connection is used")
            peer.rig.net(peer.origin).link.let { link ->
                if (peer.two) Http2Peer(link).head(3, 421, end = true) else link.feed("HTTP/1.1 421 X\r\ncontent-length: 0\r\n\r\n")
            }
            runCurrent()
            peer.answer(peer.link(), 421)
            assertIs<HttpResult.ClientError.MisdirectedRequest>(again.await())
            assertEquals(3, peer.rig.net(peer.origin).dials)
        }

    @Test
    fun aServerThatWantsHttp11GetsItAndIsNotAskedForHttp2Again() =
        runTest {
            val rig = ClientRig()
            val url = Url("$A/x")
            val call = async { rig.http.post(url, HttpContent.of(Bodies.PlainText, "x"), Bodies.Discard) }
            runCurrent()
            peer(rig, A).rst(1, HTTP_1_1_REQUIRED)
            runCurrent()
            val link = rig.link(A)
            runCurrent()
            assertEquals("POST /x HTTP/1.1", link.requestLine())
            link.feed("HTTP/1.1 201 Created\r\ncontent-length: 0\r\n\r\n")
            runCurrent()
            assertEquals(201, assertIs<HttpResult.Success<Unit>>(call.await()).status.code)
            val next = async { rig.http.get(url, Bodies.Discard) }
            runCurrent()
            assertEquals("GET /x HTTP/1.1", link.requestLine())
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 0\r\n\r\n")
            runCurrent()
            next.await().success()
            assertEquals(1, rig.offers.size, "one handshake offered HTTP/2")
            rig.cut()
        }

    private companion object {
        const val HTTP_1_1_REQUIRED = 0xd
    }
}
