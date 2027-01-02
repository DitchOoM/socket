@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpUnfinished
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.http.Unsupported
import com.ditchoom.http.Url
import com.ditchoom.http.VersionNotSpoken
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Which connection a call of the client goes on, for every version: shared or its own, moved or not, and how long it is kept. */
class HttpClientPoolTest {
    @OptIn(ProtocolAuthor::class)
    private object Unreachable : Failure {
        override val kind: FailureKind get() = FailureKind.noConnection
    }

    private val url = "https://a.test/x"

    @Test
    fun callsMadeDuringTheHandshakeShareItsOneHttp2Connection() =
        runTest {
            val rig = ClientRig()
            rig.held = CompletableDeferred()
            val one = async { rig.http.get(url, Bodies.Text) }
            val two = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            assertEquals(listOf(listOf(Http2Alpn, Http1Alpn)), rig.offers, "one handshake, offering both")
            rig.held.complete(Unit)
            runCurrent()
            val peer = peer(rig, A)
            runCurrent()
            assertEquals(listOf(1, 3), peer.wrote(Http2Peer.HEADERS).map { it.stream })
            peer.head(3)
            peer.data(3, "two", end = true)
            peer.head(1)
            peer.data(1, "one", end = true)
            runCurrent()
            assertEquals("one", one.await().success())
            assertEquals("two", two.await().success())
            val three = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            assertEquals(listOf(5), peer.wrote(Http2Peer.HEADERS).map { it.stream }, "and so does the call after them")
            peer.head(5, end = true)
            runCurrent()
            assertEquals("", three.await().success())
            assertEquals(1, rig.net(A).dials)
            rig.cut()
        }

    @Test
    fun aServerThatPicksHttp11KeepsTheHandshakesConnectionAndTheNextCallDialsItsOwn() =
        runTest {
            val rig = ClientRig()
            rig.servers[A] = Server.Http11
            val one = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            val first = rig.link(A)
            assertEquals("GET /x HTTP/1.1", first.requestLine())
            val two = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            val second = rig.link(A)
            assertEquals("GET /x HTTP/1.1", second.requestLine())
            assertEquals(1, rig.offers.size, "the version is known: no second handshake asks for it")
            second.feed(
                com.ditchoom.http.client.Origin
                    .ok("two"),
            )
            first.feed(
                com.ditchoom.http.client.Origin
                    .ok("one"),
            )
            runCurrent()
            assertEquals("one", one.await().success())
            assertEquals("two", two.await().success())
            rig.cut()
        }

    @Test
    fun aFailedHandshakeIsEveryWaitingCallsNotSentAndTheNextCallDialsAgain() =
        runTest {
            val rig = ClientRig()
            rig.servers[A] = Server.Refuses(Unreachable)
            rig.held = CompletableDeferred()
            val calls = List(3) { async { rig.http.get(url, Bodies.Text) } }
            runCurrent()
            rig.held.complete(Unit)
            runCurrent()
            for (call in calls) {
                assertEquals(
                    Unreachable,
                    assertIs<RequestNotSent.Intercepted>(assertIs<HttpResult.NotSent>(call.await()).why).why,
                )
            }
            assertEquals(1, rig.offers.size)
            assertEquals(
                0,
                rig.http.core.sites
                    .count(),
                "an origin that was never reached is forgotten",
            )
            rig.servers[A] = Server.Http2
            val again = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            val peer = peer(rig, A)
            peer.head(1, end = true)
            runCurrent()
            again.await().success()
            rig.cut()
        }

    @Test
    fun aCallerThatLeavesDuringTheHandshakeDoesNotEndItForTheOthers() =
        runTest {
            val rig = ClientRig()
            rig.held = CompletableDeferred()
            val leaves = async { rig.http.get(url, Bodies.Text) }
            val stays = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            leaves.cancel()
            runCurrent()
            rig.held.complete(Unit)
            runCurrent()
            val peer = peer(rig, A)
            assertEquals(listOf(1), peer.wrote(Http2Peer.HEADERS).map { it.stream })
            peer.head(1, end = true)
            runCurrent()
            stays.await().success()
            rig.cut()
        }

    @Test
    fun aPostAGoawayLeftUnprocessedIsSentAgainOnAnotherConnection() =
        runTest {
            val rig = ClientRig()
            val lives = async { rig.http.get(url, Bodies.Text) }
            val moves = async { rig.http.post(url, HttpContent.of(Bodies.PlainText, "order"), Bodies.Text) }
            runCurrent()
            val old = peer(rig, A)
            runCurrent()
            old.goAway(lastStream = 1, code = 0)
            runCurrent()
            val next = peer(rig, A)
            runCurrent()
            val sent = next.frames()
            assertEquals(listOf(1), sent.filter { it.type == Http2Peer.HEADERS }.map { it.stream })
            assertEquals("order", sent.filter { it.type == Http2Peer.DATA }.joinToString("") { it.text() })
            next.head(1, 201, end = true)
            old.head(1)
            old.data(1, "still here", end = true)
            runCurrent()
            assertEquals("still here", lives.await().success(), "a stream the server did take goes on")
            assertEquals(201, assertIs<HttpResult.Success<String>>(moves.await()).status.code)
            rig.cut()
        }

    /** RFC 9113 section 6.8: a server says GOAWAY twice, the second id lower: the call the first one covered moves then. */
    @Test
    fun aSecondLowerGoawayMovesTheCallTheFirstOneCovered() =
        runTest {
            val rig = ClientRig()
            val call = async { rig.http.post(url, HttpContent.of(Bodies.PlainText, "order"), Bodies.Text) }
            runCurrent()
            val old = peer(rig, A)
            runCurrent()
            old.goAway(lastStream = Int.MAX_VALUE, code = 0)
            runCurrent()
            assertEquals(1, rig.net(A).dials, "the first GOAWAY covers the call")
            old.goAway(lastStream = 0, code = 0)
            runCurrent()
            val next = peer(rig, A)
            runCurrent()
            assertEquals("order", next.wrote(Http2Peer.DATA).joinToString("") { it.text() })
            next.head(1, 201, end = true)
            runCurrent()
            assertEquals(201, assertIs<HttpResult.Success<String>>(call.await()).status.code)
            rig.cut()
        }

    /** A writer that was asked for its content cannot say it again: the call is not sent again behind its back, and says it was not processed. */
    @Test
    fun aCallAGoawayLeftUnprocessedAfterItsContentWasWrittenOnceIsNotSentAgain() =
        runTest {
            val rig = ClientRig()
            var runs = 0
            val content =
                HttpContent.streamed("text/plain", TransferTotal.Unknown) {
                    runs++
                    write { writeText("once") }.let { }
                }
            val call = async { rig.http.post(url, content, Bodies.Text) }
            runCurrent()
            val old = peer(rig, A)
            runCurrent()
            assertEquals("once", old.wrote(Http2Peer.DATA).joinToString("") { it.text() })
            old.goAway(lastStream = 0, code = 0)
            runCurrent()
            assertIs<NotProcessed>(assertIs<HttpResult.NotSent>(call.await()).why)
            assertEquals(1, runs)
            assertEquals(1, rig.net(A).dials, "no second connection was asked for it")
            rig.cut()
        }

    @Test
    fun aCallRefusedTwiceIsNotSentAndNotTriedAThirdTime() =
        runTest {
            val rig = ClientRig()
            val call = async { rig.http.post(url, HttpContent.of(Bodies.PlainText, "order"), Bodies.Text) }
            runCurrent()
            val peer = peer(rig, A)
            peer.rst(1, Http2Peer.REFUSED_STREAM)
            runCurrent()
            peer.rst(3, Http2Peer.REFUSED_STREAM)
            runCurrent()
            assertIs<NotProcessed>(assertIs<HttpResult.NotSent>(call.await()).why)
            assertEquals(listOf(1, 3), peer.wrote(Http2Peer.HEADERS).map { it.stream })
            assertEquals(1, rig.net(A).dials)
            rig.cut()
        }

    @Test
    fun aCallThatFindsEveryStreamRunningWaitsForTheNextFreeOne() =
        runTest {
            val rig = ClientRig()
            val first = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            val peer = peer(rig, A, Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1L)
            runCurrent()
            val second = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            assertEquals(listOf(1), peer.wrote(Http2Peer.HEADERS).map { it.stream })
            peer.head(1, end = true)
            runCurrent()
            assertEquals(listOf(3), peer.wrote(Http2Peer.HEADERS).map { it.stream })
            peer.head(3, end = true)
            runCurrent()
            first.await().success()
            second.await().success()
            rig.cut()
        }

    @Test
    fun aBoundedWaitForAStreamEndsBusyAndNothingWasSent() =
        runTest {
            val rig = ClientRig { it.withPool(PoolLimits.Default.withWait(Deadline.Within(3.seconds))) }
            val first = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            val peer = peer(rig, A, Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1L)
            runCurrent()
            val second = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            pass(rig, 3.seconds)
            assertEquals(HttpBusy.Streams, assertIs<RequestNotSent.AllBusy>(assertIs<HttpResult.NotSent>(second.await()).why).what)
            assertEquals(listOf(1), peer.wrote(Http2Peer.HEADERS).map { it.stream })
            peer.head(1, end = true)
            runCurrent()
            first.await().success()
            rig.cut()
        }

    @Test
    fun anIdleHttp2ConnectionSaysGoodbyeAndItsOriginIsForgotten() =
        runTest {
            val rig = ClientRig()
            val call = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            val peer = peer(rig, A)
            peer.head(1, end = true)
            runCurrent()
            call.await().success()
            pass(rig, 54.seconds)
            assertTrue(peer.wrote(Http2Peer.GOAWAY).isEmpty())
            pass(rig, 1.seconds)
            assertEquals(1, peer.wrote(Http2Peer.GOAWAY).size)
            peer.finish()
            runCurrent()
            assertEquals(
                0,
                rig.http.core.sites
                    .count(),
            )
            assertEquals(ShutdownReport.Clean.Confirmed, rig.cut())
        }

    @Test
    fun onlyAVersionNeverFallsBack() =
        runTest {
            val rig = ClientRig()
            rig.servers[A] = Server.Http11
            val only2 = HttpRequest.of(Method.Get, Url(url)).withVersions(Versions.Only(HttpVersion.Http2))
            val call = async { rig.http.send(only2, Bodies.Text) }
            runCurrent()
            assertEquals(HttpVersion.Http2, assertIs<VersionNotSpoken>(assertIs<HttpResult.NotSent>(call.await()).why).version)
            val only3 = HttpRequest.of(Method.Get, Url(url)).withVersions(Versions.Only(HttpVersion.Http3))
            assertIs<Unsupported>(assertIs<HttpResult.NotSent>(rig.http.send(only3, Bodies.Text)).why)
            rig.cut()
        }

    @Test
    fun http2WithoutTlsIsSpokenWithPriorKnowledge() =
        runTest {
            val rig = ClientRig { it.withVersions(Versions.Only(HttpVersion.Http2)) }
            val call = async { rig.http.get("http://plain.test/x", Bodies.Text) }
            runCurrent()
            val peer = peer(rig, PLAIN)
            peer.head(1, end = true)
            runCurrent()
            call.await().success()
            rig.cut()
        }

    @Test
    fun aShutdownNamesWhatItCutOnEveryOriginAndVersion() =
        runTest {
            val rig =
                ClientRig {
                    it.withPool(
                        PoolLimits.Default.withMaxConnections(1),
                    )
                }
            val sent2 = async { rig.http.post(url, HttpContent.of(Bodies.PlainText, "abc"), Bodies.Text) }
            val sent1 = async { rig.http.get("http://plain.test/a", Bodies.Text) }
            val waits = async { rig.http.get("http://plain.test/b", Bodies.Text) }
            runCurrent()
            peer(rig, A)
            rig.link(PLAIN).requestLine()
            runCurrent()
            val report = async { rig.http.shutdown(Shutdown.Immediate) }
            runCurrent()
            val unfinished = assertIs<HttpUnfinished>(assertIs<ShutdownReport.Incomplete>(report.await()).unfinished.single())
            assertEquals(2, unfinished.requests.filterIsInstance<RequestUnfinished.SentNoAck>().size, "$unfinished ${unfinished.requests}")
            assertEquals(1, unfinished.requests.filterIsInstance<RequestUnfinished.NotSent>().size, "${unfinished.requests}")
            assertIs<HttpResult.NoResponse>(sent2.await())
            assertIs<HttpResult.NoResponse>(sent1.await())
            assertIs<HttpResult.NotSent>(waits.await())
            assertIs<HttpResult.NotSent>(rig.http.get(url, Bodies.Text), "a client that ended sends nothing")
        }

    @Test
    fun aCallFilledBeforeItsOriginWasForgottenGoesOnTheOriginsOneConnectionOfNow() =
        runTest {
            val rig = ClientRig()
            val url = "https://a.test/x"
            val warm = async { rig.http.get(url, Bodies.Discard) }
            runCurrent()
            peer(rig, A).head(1, 200, end = true)
            runCurrent()
            warm.await().success()
            // Its request is being filled when the origin's last connection ends.
            val early =
                rig.http
                    .at(A)
                    .begin(Route(Method.Get, ReplaySafety.Safe))
                    .also { it.path("/early") }
            rig.net(A).link.lose()
            runCurrent()
            assertEquals(
                0,
                rig.http.core.sites
                    .count(),
            )
            val calls = listOf(async { rig.http.get(url, Bodies.Discard) }, async { BuiltRequest(early).readResult(Bodies.Discard) })
            runCurrent()
            val peer = peer(rig, A)
            for (stream in listOf(1, 3)) peer.head(stream, 200, end = true)
            runCurrent()
            for (call in calls) call.await().success()
            assertEquals(2, rig.net(A).dials, "one connection before, and one now for both")
            assertEquals(
                1,
                rig.http.core.sites
                    .count(),
            )
            rig.cut()
        }

    @Test
    fun aCallWaitsForTheSharedDialAsLongAsThePoolAllowsAndTheDialGoesOn() =
        runTest {
            val rig = ClientRig { it.withPool(PoolLimits.Default.withWait(Deadline.Within(1.seconds))) }
            rig.held = CompletableDeferred()
            val calls = List(2) { async { rig.http.get("https://a.test/x", Bodies.Discard) } }
            runCurrent()
            pass(rig, 999.milliseconds)
            assertTrue(calls.all { it.isActive })
            pass(rig, 1.milliseconds)
            for (call in calls) assertIs<RequestNotSent.AllBusy>(assertIs<HttpResult.NotSent>(call.await()).why)
            // The handshake was late, not lost: the next call goes on its connection.
            rig.held.complete(Unit)
            runCurrent()
            val next = async { rig.http.get("https://a.test/x", Bodies.Discard) }
            runCurrent()
            peer(rig, A).head(1, 200, end = true)
            runCurrent()
            next.await().success()
            assertEquals(1, rig.offers.size)
            rig.cut()
        }
}
