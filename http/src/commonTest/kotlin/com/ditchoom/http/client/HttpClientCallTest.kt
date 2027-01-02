@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.BadUrl
import com.ditchoom.http.FieldNames
import com.ditchoom.http.Method
import com.ditchoom.http.NotFollowed
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RedirectChain
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.ResponseLost
import com.ditchoom.http.ResponseTooLarge
import com.ditchoom.http.Status
import com.ditchoom.http.Trailers
import com.ditchoom.http.UrlProblem
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.ClientRig.Companion.B
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.http.valueText
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.EvidenceLimits
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LengthMismatch
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.OriginalSize
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.TransferProgress
import com.ditchoom.sansio.TransferState
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** One call of the client from its request to its result: redirects, the stages, content lent to a block, content written beside the call. */
class HttpClientCallTest {
    @OptIn(ProtocolAuthor::class)
    private object Unreachable : Failure {
        override val kind: FailureKind get() = FailureKind.noConnection
    }

    private class Oops : RuntimeException()

    private val url = "https://a.test/x"
    private val plain = "http://plain.test/x"

    private fun ok(text: String) =
        com.ditchoom.http.client.Origin
            .ok(text)

    // ── before anything is sent ──────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aTextThatIsNoUrlIsNotSentAndSaysWhere() =
        runTest {
            val rig = ClientRig()
            val refused = assertIs<HttpResult.NotSent>(rig.http.get("https://a.test/x y", Bodies.Text))
            assertEquals(BadUrl(UrlProblem.BadTarget(16)), refused.why)
            var ran = 0
            assertIs<BadUrl>(assertIs<HttpResult.NotSent>(rig.http.get("a.test") { ran++ }).why)
            assertEquals(0, ran)
            assertTrue(rig.offers.isEmpty())
            rig.cut()
        }

    @Test
    fun oneTrackingServesManyCallsAndEachCountsForItself() =
        runTest {
            val rig = ClientRig()
            val seen = LinkedHashSet<TransferProgress>()
            val track = CallTracking.Default.onDownload { seen.add(it) }
            val request = HttpRequest.of(Method.Get, plain)
            val calls = List(2) { async { rig.http.send(request, Bodies.Text, track) } }
            runCurrent()
            val links = List(2) { rig.link(PLAIN) }
            links[0].feed(ok("12345"))
            links[1].feed("HTTP/1.1 200 OK\r\ncontent-length: 4\r\n\r\n12")
            runCurrent()
            assertEquals("12345", calls[0].await().success())
            val (whole, half) = seen.toList()
            assertEquals(5L, whole.received.inWholeBytes)
            assertEquals(TransferTotal.Known(5.bytes), whole.total)
            assertIs<TransferState.Over>(whole.state)
            // What the callback gave is read whenever its owner likes, and goes on.
            assertEquals(2L, half.received.inWholeBytes)
            links[1].feed("34")
            runCurrent()
            assertEquals(4L, half.received.inWholeBytes)
            calls[1].await().success()
            assertEquals(2, seen.size)
            rig.cut()
        }

    // ── redirects and stages ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aRedirectToAnotherOriginIsFollowedThereWithoutTheCredentials() =
        runTest {
            val rig = ClientRig()
            val request =
                HttpRequest
                    .of(
                        Method.Get,
                        url,
                    ).withField(FieldNames.Authorization, "Bearer t")
                    .withField(FieldNames.Accept, "text/plain")
            var hops = 0
            val call =
                async {
                    rig.http.send(request) {
                        hops = chain.hops.size
                        val text = StringBuilder()
                        body.readEach { text.append(readString()) }
                        text.toString()
                    }
                }
            runCurrent()
            peer(rig, A).also {
                it.head(1, 302, "location" to "http://plain.test/new")
                it.data(1, "gone", end = true)
            }
            runCurrent()
            // https to http is never followed: the redirect is the answer.
            val stopped = assertIs<HttpResult.Redirection.NotFollowed>(call.await())
            assertSame(NotFollowed.ToCleartext, stopped.why)
            assertEquals("gone", stopped.content.decodeToString())
            assertEquals(0, hops)

            rig.servers[B] = Server.Http11
            val again = async { rig.http.send(request) { chain.hops.map { it.to.toString() } } }
            runCurrent()
            Http2Peer(rig.net(A).link).head(3, 302, "location" to "https://b.test/new", end = true)
            runCurrent()
            val b = rig.link(B)
            val sent = b.written()
            assertTrue("accept: text/plain" in sent.lowercase(), sent)
            assertFalse("Bearer t" in sent, sent)
            b.feed(ok(""))
            runCurrent()
            assertEquals(listOf("https://b.test/new"), again.await().success())
            rig.cut()
        }

    @Test
    fun aRedirectThatKeepsTheMethodSendsWholeContentAgainAndStreamedContentNever() =
        runTest {
            val rig = ClientRig()
            val whole = async { rig.http.put(plain, HttpContent.of(Bodies.PlainText, "payload"), Bodies.Text) }
            runCurrent()
            val link = rig.link(PLAIN)
            assertTrue(link.written().endsWith("payload"))
            link.feed("HTTP/1.1 307 Temporary\r\nlocation: /y\r\ncontent-length: 0\r\n\r\n")
            runCurrent()
            val second = link.written()
            assertTrue(second.startsWith("PUT /y HTTP/1.1") && second.endsWith("payload"), second)
            assertTrue("content-type: text/plain; charset=utf-8" in second.lowercase(), second)
            link.feed(ok("done"))
            runCurrent()
            assertEquals("done", whole.await().success())

            val streamed = HttpContent.streamed("text/plain", TransferTotal.Unknown) { write { writeText("once") }.let { } }
            val once = async { rig.http.put(plain, streamed, Bodies.Text) }
            runCurrent()
            link.feed("HTTP/1.1 307 Temporary\r\nlocation: /z\r\ncontent-length: 0\r\n\r\n")
            runCurrent()
            assertSame(NotFollowed.ContentNotRepeatable, assertIs<HttpResult.Redirection.NotFollowed>(once.await()).why)
            rig.cut()
        }

    @Test
    fun aRedirectWhosePlaceCannotBeReachedMayHaveActed() =
        runTest {
            val rig = ClientRig()
            rig.servers[B] = Server.Refuses(Unreachable)
            val call = async { rig.http.post(url, HttpContent.of(Bodies.PlainText, "order"), Bodies.Text) }
            runCurrent()
            peer(rig, A).head(1, 303, "location" to "https://b.test/done", end = true)
            runCurrent()
            // The first server took the order: "not sent" would say that sending it again is safe.
            val next = assertIs<ResponseLost.NextNotSent>(assertIs<HttpResult.NoResponse>(call.await()).why).why
            assertEquals(Unreachable, assertIs<RequestNotSent.Intercepted>(next).why)
            rig.cut()
        }

    @Test
    fun aRedirectBodyOverTheBoundResetsItsStreamAndTheCallGoesOn() =
        runTest {
            val rig = ClientRig()
            val call = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            val peer = peer(rig, A)
            peer.head(1, 302, "location" to "/b")
            peer.data(1, 16_000)
            peer.data(1, 16_000)
            runCurrent()
            val frames = peer.frames()
            assertTrue(frames.any { it.type == Http2Peer.RST_STREAM && it.stream == 1 }, "$frames")
            peer.head(3, end = true)
            runCurrent()
            call.await().success()
            rig.cut()
        }

    @Test
    fun everyHopGoesThroughTheStages() =
        runTest {
            val seen = ArrayList<String>()
            val stage =
                HopStage { request, next ->
                    seen.add("${request.method} ${request.url}")
                    next.send(request).also { answer -> answer.fold({ seen.add("${it.head.status.code}") }, { seen.add("$it") }) }
                }
            val rig = ClientRig { it.withStage(stage) }
            val decoded = async { rig.http.get(plain, Bodies.Text) }
            runCurrent()
            val link = rig.link(PLAIN)
            link.feed("HTTP/1.1 301 Moved\r\nlocation: https://b.test/new\r\ncontent-length: 0\r\n\r\n")
            runCurrent()
            val b = peer(rig, B)
            b.head(1)
            b.data(1, "there", end = true)
            runCurrent()
            assertEquals("there", decoded.await().success())
            val lent = async { rig.http.get("https://b.test/lent") { head.status.code } }
            runCurrent()
            b.head(3, 204, end = true)
            runCurrent()
            assertEquals(204, lent.await().success())
            val origins = async { rig.http.at(B).get(com.ditchoom.http.RequestTarget("/at"), Bodies.Text) }
            runCurrent()
            b.head(5, 404, end = true)
            runCurrent()
            assertIs<HttpResult.ClientError.NotFound>(origins.await())
            assertEquals(
                listOf(
                    "GET http://plain.test/x",
                    "301",
                    "GET https://b.test/new",
                    "200",
                    "GET https://b.test/lent",
                    "204",
                    "GET https://b.test/at",
                    "404",
                ),
                seen,
            )
            rig.cut()
        }

    // ── content lent to the block ────────────────────────────────────────────────────────────────────────────────

    @Test
    fun theBlockReadsTheConnectionsOwnBytesAsTheyArrive() =
        runTest {
            val rig = ClientRig()
            val seen = ArrayList<String>()
            val goOn = CompletableDeferred<Unit>()
            val call =
                async {
                    rig.http.get(plain) {
                        body.read { seen.add(readString()) }.let { }
                        goOn.await()
                        body.readEach { seen.add(readString()) }
                        head.status.code
                    }
                }
            runCurrent()
            val link = rig.link(PLAIN)
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 9\r\n\r\none")
            runCurrent()
            assertEquals(listOf("one"), seen, "read before the rest was sent")
            link.feed("two")
            assertEquals(1, link.keptOutstanding, "the connection's own piece waits for the block, not a copy of it")
            goOn.complete(Unit)
            runCurrent()
            assertEquals(0, link.keptOutstanding)
            link.feed("end")
            runCurrent()
            assertEquals(200, call.await().success())
            assertEquals(listOf("one", "two", "end"), seen)
            val next = async { rig.http.get(plain, Bodies.Text) }
            runCurrent()
            assertEquals("GET /x HTTP/1.1", link.requestLine().also { link.feed(ok("")) }, "the connection is used again")
            runCurrent()
            next.await().success()
            rig.cut()
        }

    @Test
    fun aContentCutAsTheBlockReadsItIsIncompleteWithItsHeadAndHowFarItCame() =
        runTest {
            val rig = ClientRig()
            val call = async { rig.http.get(plain) { body.readEach { skip() } } }
            runCurrent()
            val link = rig.link(PLAIN)
            link.feed("HTTP/1.1 206 Partial\r\netag: \"v1\"\r\ncontent-length: 10\r\n\r\n1234")
            runCurrent()
            link.lose()
            runCurrent()
            val cut = assertIs<HttpResult.Incomplete>(call.await())
            assertEquals(206, cut.status.code)
            assertEquals(4L, cut.received.inWholeBytes)
            assertEquals("\"v1\"", cut.head.fields.valueText(0))

            val decoded = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            val peer = peer(rig, A)
            peer.head(1, 200, "etag" to "v2")
            peer.data(1, "12345")
            peer.rst(1, Http2Peer.INTERNAL_ERROR)
            runCurrent()
            val cut2 = assertIs<HttpResult.Incomplete>(decoded.await())
            assertEquals(5L, cut2.received.inWholeBytes)
            assertEquals("v2", cut2.head.fields.valueText(0))
            assertIs<End.PeerReset>(cut2.why)
            rig.cut()
        }

    @Test
    fun anErrorCutInItsContentIsStillThatErrorWithTruncatedEvidence() =
        runTest {
            val rig = ClientRig()
            val call = async { rig.http.get(plain) { error("not run") } }
            runCurrent()
            val link = rig.link(PLAIN)
            link.feed("HTTP/1.1 503 No\r\ncontent-length: 10\r\n\r\nbusy")
            link.lose()
            runCurrent()
            val no = assertIs<HttpResult.ServerError.ServiceUnavailable>(call.await())
            assertEquals("busy", no.content.decodeToString())
            assertTrue(no.content.truncated)
            rig.cut()
        }

    @Test
    fun whatTheBlockLeavesUnreadEndsItsStreamAndNothingElse() =
        runTest {
            val rig = ClientRig()
            val leaves = async { rig.http.get(url) { head.status.code } }
            val throws = async { runCatching { rig.http.get(url) { throw Oops() } } }
            val cancelled = async { rig.http.get(url) { awaitCancellation() } }
            val stays = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            val peer = peer(rig, A)
            for (stream in listOf(1, 3, 5)) {
                peer.head(stream)
                peer.data(stream, "some")
            }
            runCurrent()
            cancelled.cancel()
            runCurrent()
            assertEquals(200, leaves.await().success())
            assertIs<Oops>(throws.await().exceptionOrNull())
            assertEquals(listOf(1, 3, 5), peer.wrote(Http2Peer.RST_STREAM).map { it.stream }.sorted())
            peer.head(7, end = true)
            runCurrent()
            stays.await().success()
            assertEquals(0, rig.net(A).link.keptOutstanding)
            rig.cut()
        }

    /** What the block says, by leaving the function around the call: `return` in an inline block skips everything that follows it. */
    private suspend fun leaves(
        http: HttpClient,
        url: String,
        readsAll: Boolean,
    ): String {
        val never =
            http.get(url) {
                if (readsAll) body.readEach { skip() }
                return "left with ${head.status.code}"
            }
        return "returned $never"
    }

    @Test
    fun aBlockThatReturnsFromTheFunctionAroundItGivesTheConnectionBackLikeAnyOther() =
        runTest {
            // Read to its end, the connection is used again; with much left it is closed. Either way the client has it back.
            for (readsAll in listOf(true, false)) {
                val rig = ClientRig()
                val early = async { leaves(rig.http, plain, readsAll) }
                runCurrent()
                val link = rig.link(PLAIN)
                link.feed(if (readsAll) ok("whole") else "HTTP/1.1 200 OK\r\ncontent-length: 20000\r\n\r\n0123456789")
                runCurrent()
                assertEquals("left with 200", early.await())
                assertEquals(!readsAll, link.isEnded)
                assertEquals(0, link.keptOutstanding)
                assertEquals(
                    0,
                    rig.http.core.sites
                        .at(PLAIN)
                        .own
                        .lentCount(),
                    "nothing is still lent",
                )
                val ending = async { rig.http.shutdown(Shutdown.Graceful(1.seconds)) }
                runCurrent()
                // An idle connection says goodbye, and the server its own.
                if (readsAll) link.finish()
                runCurrent()
                assertTrue(ending.isCompleted, "and nothing holds the client open")
                assertEquals(ShutdownReport.Clean.Confirmed, ending.await())
            }
        }

    @Test
    fun anAnswerPastTheBoundEndsThereThoughTheServerNeverStops() =
        runTest {
            val rig = ClientRig { it.withMaxContentBytes(8.bytes) }
            // Over HTTP/1.1 the connection goes with it, over HTTP/2 the one stream.
            val one = async { rig.http.get(plain, Bodies.Text) }
            runCurrent()
            val link = rig.link(PLAIN)
            link.feed("HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n6\r\nabcdef\r\n6\r\nghijkl\r\n")
            runCurrent()
            // The server said yes: the head is there, and so is the start of the content that was too much.
            val big = assertIs<HttpResult.Unreadable>(one.await())
            assertEquals(Status.Ok, big.status)
            assertEquals("chunked", big.head.fields.valueText(0))
            assertEquals(8.bytes, assertIs<ResponseTooLarge>(big.why).allowed)
            assertTrue(big.content.decodeToString().startsWith("abcdef"), big.content.decodeToString())
            assertTrue(big.content.truncated)
            assertTrue(link.isEnded)
            assertEquals(0, link.keptOutstanding)

            val two = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            val peer = peer(rig, A)
            peer.head(1, 200)
            peer.data(1, 6)
            peer.data(1, 6)
            runCurrent()
            assertIs<ResponseTooLarge>(assertIs<HttpResult.Unreadable>(two.await()).why)
            assertEquals(1, peer.wrote(Http2Peer.RST_STREAM).size)

            // A "no" is still that answer, with the start of its content.
            val no = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            peer.head(3, 500)
            peer.data(3, "abcdef")
            peer.data(3, "ghijkl")
            runCurrent()
            val answer = assertIs<HttpResult.ServerError.InternalServerError>(no.await())
            assertEquals("abcdef", answer.content.decodeToString())
            assertEquals(OriginalSize.AtLeast(7), answer.content.originalSize, "one byte at least was left out")
            rig.cut()
        }

    @Test
    fun anErrorKeepsAsMuchOfItsContentAsTheSettingsSay() =
        runTest {
            val rig = ClientRig { it.withEvidence(EvidenceLimits.Default.withPerFailureBytes(3)) }
            val calls = listOf(async { rig.http.get(plain, Bodies.Text) }, async { rig.http.get(plain) { "read" } })
            runCurrent()
            repeat(2) { rig.link(PLAIN).feed("HTTP/1.1 500 X\r\ncontent-length: 6\r\n\r\nabcdef") }
            runCurrent()
            for (call in calls) {
                val answer = assertIs<HttpResult.ServerError.InternalServerError>(call.await())
                assertEquals("abc", answer.content.decodeToString())
                assertEquals(OriginalSize.Exactly(6), answer.content.originalSize)
            }
            rig.cut()
        }

    @Test
    fun aRequestThatWantsRefusalsWholeKeepsThemUpToMaxContentBytes() =
        runTest {
            val rig = ClientRig { it.withEvidence(EvidenceLimits.Default.withPerFailureBytes(3)).withMaxContentBytes(8.bytes) }

            suspend fun refused(answer: String): Evidence {
                val call = async { rig.http.send(HttpRequest.of(Method.Get, plain).withWholeRefusals()) { "read" } }
                runCurrent()
                val link = rig.link(PLAIN)
                link.feed(answer)
                runCurrent()
                link.lose()
                runCurrent()
                return assertIs<HttpResult.ServerError.InternalServerError>(call.await()).content
            }
            val whole = refused("HTTP/1.1 500 X\r\ncontent-length: 6\r\n\r\nabcdef")
            assertEquals("abcdef", whole.decodeToString())
            assertEquals(OriginalSize.Exactly(6), whole.originalSize)
            // Cut by the server: no more than what came is known. Cut at the client's bound: one byte more at least.
            val cut = refused("HTTP/1.1 500 X\r\ncontent-length: 6\r\n\r\nabcd")
            assertEquals("abcd", cut.decodeToString())
            assertEquals(OriginalSize.AtLeast(4), cut.originalSize)
            val long = refused("HTTP/1.1 500 X\r\ncontent-length: 12\r\n\r\nabcdefghijkl")
            assertTrue(long.originalSize.bytes > long.size, "$long")
            rig.cut()
        }

    /** What a generated method does: its interface cannot be inline, so its block is a value. */
    private suspend fun <T> photo(
        http: HttpClient,
        read: suspend HttpResponse.() -> T,
    ): HttpResult<T> {
        val call = http.at(PLAIN).begin(Route(Method.Get, ReplaySafety.Safe))
        call.path("/photo")
        return BuiltRequest(call).readLent { read() }
    }

    @Test
    fun aGeneratedMethodLendsItsAnswerToABlock() =
        runTest {
            val rig = ClientRig()
            val whole =
                async {
                    photo(rig.http) {
                        val text = StringBuilder()
                        body.readEach { text.append(readString()) }
                        "$text, ${download.received.inWholeBytes} bytes"
                    }
                }
            runCurrent()
            val link = rig.link(PLAIN)
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 4\r\n\r\nab")
            runCurrent()
            link.feed("cd")
            runCurrent()
            assertEquals("abcd, 4 bytes", whole.await().success())
            var ran = 0
            val missing = async { photo(rig.http) { ran++ } }
            runCurrent()
            link.feed("HTTP/1.1 404 X\r\ncontent-length: 0\r\n\r\n")
            runCurrent()
            assertIs<HttpResult.ClientError.NotFound>(missing.await())
            assertEquals(0, ran)
            assertEquals(1, rig.net(PLAIN).dials)
            rig.cut()
        }

    @Test
    fun aBlockThatStopsInAPieceGivesItBackAndTheOthersOfTheConnectionGoOn() =
        runTest {
            val rig = ClientRig()
            val thrown = async { runCatching { rig.http.get(url) { body.readEach { throw Oops() } } } }
            val cancelled = async { rig.http.get(url) { body.readEach { awaitCancellation() } } }
            val left = async { rig.http.get(url) { body.read { readByte() }.let { } } }
            runCurrent()
            val peer = peer(rig, A)
            for (stream in listOf(1, 3, 5)) {
                peer.head(stream, 200)
                peer.data(stream, 1_000)
                peer.data(stream, 1_000)
            }
            runCurrent()
            assertIs<Oops>(thrown.await().exceptionOrNull())
            left.await().success()
            cancelled.cancel()
            runCurrent()
            assertEquals(0, rig.net(A).link.keptOutstanding, "the piece each was in, and the one behind it")
            assertFalse(rig.net(A).link.isEnded)
            rig.cut()
        }

    @Test
    fun aResponseKeptPastItsBlockIsRefusedByEveryGetterAtOnceAndAfterTheNextCall() =
        runTest {
            val rig = ClientRig()
            val kept = ArrayList<HttpResponse>()
            val heads = ArrayList<ReceivedHead>()

            fun allRefuse() {
                val response = kept[0]
                val head = heads[0]
                val getters =
                    listOf<Pair<String, () -> Any>>(
                        "head" to { response.head },
                        "body" to { response.body },
                        "trailers" to { response.trailers() },
                        "chain" to { response.chain },
                        "download" to { response.download },
                        "head.status" to { head.status },
                        "head.version" to { head.version },
                        "head.fields" to { head.fields },
                        "head.toHead" to { head.toHead(BufferFactory.managed()) },
                    )
                for ((name, getter) in getters) assertFailsWith<ResponseAfterBlock>(name) { getter() }.let { }
            }
            for (call in 1..2) {
                val one =
                    async {
                        rig.http.get(plain) {
                            kept.add(this)
                            heads.add(head)
                            if (call == 1) assertEquals("1", head.fields.valueText(1))
                            body.readEach { skip() }
                        }
                    }
                runCurrent()
                val link = if (call == 1) rig.link(PLAIN) else rig.net(PLAIN).link
                link.feed("HTTP/1.1 200 OK\r\ncontent-length: 2\r\nx-call: $call\r\n\r\nok")
                runCurrent()
                one.await().success()
                allRefuse()
            }
            rig.cut()
        }

    @Test
    fun theLastFewBytesABlockLeavesComeInByThemselvesAndTheHttp11ConnectionIsUsedAgain() =
        runTest {
            val rig = ClientRig()
            val early = async { rig.http.get(plain) { head.status.code } }
            runCurrent()
            val link = rig.link(PLAIN)
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 20\r\n\r\n0123456789")
            runCurrent()
            assertEquals(200, early.await().success(), "nobody waits for the rest")
            link.requestLine().let { }
            assertFalse(link.isEnded)
            link.feed("0123456789")
            assertEquals(0, link.keptOutstanding)
            val next = async { rig.http.get(plain, Bodies.Text) }
            runCurrent()
            assertEquals("GET /x HTTP/1.1", link.requestLine())
            link.feed(ok("next"))
            runCurrent()
            assertEquals("next", next.await().success())
            assertEquals(1, rig.net(PLAIN).dials)
            rig.cut()
        }

    @Test
    fun aRestThatIsLateOrLongOrOfUnknownLengthClosesTheHttp11Connection() =
        runTest {
            val heads =
                listOf(
                    "content-length: 20\r\n\r\n0123456789" to 1,
                    "content-length: 20000\r\n\r\n0123456789" to 0,
                    "transfer-encoding: chunked\r\n\r\n1\r\nx\r\n" to 0,
                )
            for ((head, seconds) in heads) {
                val rig = ClientRig()
                val early = async { rig.http.get(plain) { this.head.status.code } }
                runCurrent()
                val link = rig.link(PLAIN)
                link.feed("HTTP/1.1 200 OK\r\n$head")
                runCurrent()
                early.await().success()
                assertEquals(seconds == 0, link.isEnded, head)
                pass(rig, 1.seconds)
                assertTrue(link.isEnded, head)
                rig.cut()
            }
        }

    @Test
    fun aConnectionThatStillReceivesALeftoverIsBusyAndTheClientsEndEndsIt() =
        runTest {
            for (how in listOf(Shutdown.Immediate, Shutdown.Graceful(5.seconds))) {
                val rig = ClientRig()
                val early = async { rig.http.get(plain) { head.status.code } }
                runCurrent()
                val link = rig.link(PLAIN)
                link.feed("HTTP/1.1 200 OK\r\ncontent-length: 20\r\n\r\n0123456789")
                runCurrent()
                early.await().success()
                val pool =
                    rig.http.core.sites
                        .at(PLAIN)
                        .own
                assertEquals(1, pool.lentCount())
                assertEquals(0, pool.idleCount())
                val ending = async { rig.http.shutdown(how) }
                runCurrent()
                if (how is Shutdown.Graceful) {
                    assertFalse(ending.isCompleted, "it is let finish")
                    link.feed("0123456789")
                    runCurrent()
                    link.finish()
                    runCurrent()
                }
                assertTrue(ending.isCompleted, "$how")
                assertEquals(ShutdownReport.Clean.Confirmed, ending.await(), "the call had its answer")
                assertTrue(link.isEnded)
                assertEquals(0, link.keptOutstanding)
            }
        }

    @Test
    fun trailersAreThereOnceTheContentWasReadToItsEnd() =
        runTest {
            val rig = ClientRig()
            val seen = ArrayList<Trailers>()
            val call =
                async {
                    rig.http.get(url) {
                        seen.add(trailers())
                        body.readEach { skip() }
                        seen.add(trailers())
                        (trailers() as Trailers.Received).fields.valueText(0)
                    }
                }
            runCurrent()
            val peer = peer(rig, A)
            peer.head(1)
            peer.data(1, "x")
            peer.trailers(1, "x-sum" to "42")
            runCurrent()
            assertEquals("42", call.await().success())
            assertSame(Trailers.NotReached, seen[0])
            rig.cut()
        }

    // ── content written beside the call ──────────────────────────────────────────────────────────────────────────

    @Test
    fun streamedContentGoesOutAsItIsWrittenWhileTheAnswerIsRead() =
        runTest {
            val rig = ClientRig()
            val answered = CompletableDeferred<Unit>()
            val uploads = LinkedHashSet<TransferProgress>()
            val track = CallTracking.Default.onUpload { uploads.add(it) }
            val content =
                HttpContent.streamed("text/plain", TransferTotal.Unknown) {
                    write { writeText("ping") }.let { }
                    answered.await()
                    write { writeText("pong") }.let { }
                }
            val call =
                async {
                    rig.http.send(HttpRequest.of(Method.Post, url).withContent(content), track) {
                        val text = StringBuilder()
                        body.read { text.append(readString()) }.let { }
                        answered.complete(Unit)
                        body.readEach { text.append(readString()) }
                        text.toString()
                    }
                }
            runCurrent()
            val peer = peer(rig, A)
            runCurrent()
            assertEquals("ping", peer.wrote(Http2Peer.DATA).joinToString("") { it.text() })
            peer.head(1)
            peer.data(1, "got ping")
            runCurrent()
            val rest = peer.wrote(Http2Peer.DATA)
            assertEquals("pong", rest.joinToString("") { it.text() })
            assertTrue(rest.last().endStream)
            peer.data(1, " got pong", end = true)
            runCurrent()
            assertEquals("got ping got pong", call.await().success())
            assertEquals(8L, uploads.single().sent.inWholeBytes)
            rig.cut()
        }

    @Test
    fun aNoDuringTheUploadStopsTheWriterAndIsTheAnswer() =
        runTest {
            for (at in listOf(url, plain)) {
                val rig = ClientRig()
                var wrote: Outcome<Unit, Failure> = Outcome.Ok
                val more = CompletableDeferred<Unit>()
                val content =
                    HttpContent.streamed("text/plain", TransferTotal.Known(100.bytes)) {
                        write { writeText("part") }.let { }
                        more.await()
                        wrote = write { writeText("more") }
                    }
                val call = async { rig.http.put(at, content, Bodies.Discard) }
                runCurrent()
                if (at == url) {
                    peer(rig, A).also {
                        runCurrent()
                        it.head(1, 413)
                    }
                } else {
                    rig.link(PLAIN).feed("HTTP/1.1 413 Too Large\r\ncontent-length: 4\r\n\r\n")
                }
                runCurrent()
                more.complete(Unit)
                runCurrent()
                assertIs<End.WeReset>(wrote.fold({ error("the write went through") }, { it }))
                if (at == url) Http2Peer(rig.net(A).link).data(1, "big!", end = true) else rig.net(PLAIN).link.feed("big!")
                runCurrent()
                assertEquals("big!", assertIs<HttpResult.ClientError.ContentTooLarge>(call.await()).content.decodeToString())
                rig.cut()
            }
        }

    @Test
    fun whatTheWriterThrowsEndsTheCallAndIsThrownToItsCaller() =
        runTest {
            val rig = ClientRig()
            val content = HttpContent.streamed("text/plain", TransferTotal.Unknown) { throw Oops() }
            val call = async { runCatching { rig.http.put(url, content, Bodies.Discard) } }
            runCurrent()
            val peer = peer(rig, A)
            runCurrent()
            assertIs<Oops>(call.await().exceptionOrNull())
            assertEquals(listOf(1), peer.wrote(Http2Peer.RST_STREAM).map { it.stream })
            rig.cut()
        }

    @Test
    fun contentThatIsNotItsDeclaredLengthEndsTheCallAndSaysBothCounts() =
        runTest {
            for (at in listOf(url, plain)) {
                val rig = ClientRig()
                val content = HttpContent.streamed("text/plain", TransferTotal.Known(3.bytes)) { write { writeText("four") }.let { } }
                val began = currentTime
                val call = async { rig.http.put(at, content, Bodies.Discard) }
                runCurrent()
                if (at == url) peer(rig, A) else rig.link(PLAIN)
                runCurrent()
                val why =
                    assertIs<LengthMismatch>(
                        assertIs<End.Lost>(
                            assertIs<ResponseLost.ConnectionEnded>(assertIs<HttpResult.NoResponse>(call.await()).why).end,
                        ).cause.let {
                            assertIs<LossCause.Failed>(it).failure
                        },
                    )
                assertEquals(began, currentTime, "the call waited for a piece that nobody has")
                assertEquals(3L to 4L, why.declared to why.sent)
                rig.cut()
            }
        }

    @OptIn(ProtocolAuthor::class)
    private class SourceFailed : Failure {
        override val kind: FailureKind get() = FailureKind.declined
    }

    @Test
    fun aSourceThatFailsHalfWayIsToldAsItsOwnFailureAndNotAsAShortLength() =
        runTest {
            for (at in listOf(url, plain)) {
                val rig = ClientRig()
                val disk = SourceFailed()
                // Known to be 10 bytes, 4 written, then the file cannot be read: the block ends the call by saying why.
                val content =
                    HttpContent.streamed("text/plain", TransferTotal.Known(10.bytes)) {
                        write { writeText("four") }.let { }
                        fail(disk)
                    }
                val call = async { rig.http.put(at, content, Bodies.Discard) }
                runCurrent()
                if (at == url) peer(rig, A) else rig.link(PLAIN)
                runCurrent()
                assertSame(
                    disk,
                    assertIs<ResponseLost.Intercepted>(assertIs<HttpResult.NoResponse>(call.await()).why).why,
                    "$at: not a LengthMismatch(10, 4)",
                )
                rig.cut()
            }
        }

    /** A block that catches everything catches what [RequestBody.fail] throws too: half a content is never sent as a whole one, whatever the block does next. */
    @Test
    fun aFailureTheWritersOwnCodeSwallowedStillEndsTheCall() =
        runTest {
            val after =
                mapOf<String, suspend RequestBody.() -> Unit>(
                    "returns" to { },
                    "ends the content" to { closeWrite().let { } },
                    "throws another" to { error("the app's own") },
                )
            for ((name, next) in after) {
                for (at in listOf(url, plain)) {
                    val rig = ClientRig()
                    val disk = SourceFailed()
                    val content =
                        HttpContent.streamed("text/plain", TransferTotal.Unknown) {
                            write { writeText("half") }.let { }
                            try {
                                fail(disk)
                                // swallowed-cause-ok: a block that swallows it is what is tested
                            } catch (_: Throwable) {
                                next()
                            }
                        }
                    val call = async { rig.http.put(at, content, Bodies.Discard) }
                    runCurrent()
                    val h2 = if (at == url) peer(rig, A) else null
                    val h1 = if (at == url) null else rig.link(PLAIN)
                    runCurrent()
                    assertSame(
                        disk,
                        assertIs<ResponseLost.Intercepted>(assertIs<HttpResult.NoResponse>(call.await()).why).why,
                        "$name, $at",
                    )
                    h2?.let { assertTrue(it.wrote(Http2Peer.DATA).none { data -> data.endStream }, "$name: no end of the content") }
                    h1?.let {
                        assertTrue(
                            "0\r\n\r\n" !in it.writtenBytes().run { ByteArray(remaining()) { readByte() }.decodeToString() },
                            "$name: no last chunk",
                        )
                    }
                    rig.cut()
                }
            }
        }

    @Test
    fun streamedContentNobodyAskedForMovesWithItsCall() =
        runTest {
            val rig = ClientRig()
            val first = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            val old = peer(rig, A, Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1L)
            runCurrent()
            var runs = 0
            val content =
                HttpContent.streamed("text/plain", TransferTotal.Unknown) {
                    runs++
                    write { writeText("moved") }.let { }
                }
            val call = async { rig.http.put(url, content, Bodies.Text) }
            runCurrent()
            old.goAway(lastStream = 1, code = 0)
            runCurrent()
            assertEquals(0, runs, "waiting for a stream, nothing was asked of the writer")
            val next = peer(rig, A)
            runCurrent()
            assertEquals("moved", next.wrote(Http2Peer.DATA).joinToString("") { it.text() })
            assertEquals(1, runs)
            next.head(1, end = true)
            old.head(1, end = true)
            runCurrent()
            call.await().success()
            first.await().success()
            rig.cut()
        }

    @Test
    fun aCancelledCallEndsItsWriterAndItsStream() =
        runTest {
            val rig = ClientRig()
            var ended = false
            val content =
                HttpContent.streamed("text/plain", TransferTotal.Unknown) {
                    try {
                        awaitCancellation()
                    } finally {
                        ended = true
                    }
                }
            val call = async { rig.http.put(url, content, Bodies.Text) }
            runCurrent()
            val peer = peer(rig, A)
            runCurrent()
            call.cancel()
            runCurrent()
            assertTrue(ended && call.isCancelled)
            assertEquals(listOf(1), peer.wrote(Http2Peer.RST_STREAM).map { it.stream })
            assertFailsWith<kotlinx.coroutines.CancellationException> { call.await() }
            rig.cut()
        }

    @Test
    fun theChainOfAPlainAnswerIsNone() =
        runTest {
            val rig = ClientRig()
            val call = async { rig.http.get(plain) { chain } }
            runCurrent()
            rig.link(PLAIN).feed(ok(""))
            runCurrent()
            assertSame(RedirectChain.None, call.await().success())
            rig.cut()
        }
}
