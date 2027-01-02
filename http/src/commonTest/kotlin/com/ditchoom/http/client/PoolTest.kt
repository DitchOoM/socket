package com.ditchoom.http.client

import com.ditchoom.http.AnsweredLater
import com.ditchoom.http.AnsweredNo
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.RetryHint
import com.ditchoom.http.Undecodable
import com.ditchoom.http.h1.H1Frame
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EvidenceReleased
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.OriginalSize
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * The HTTP/1.1 pool's rules, each on a scripted origin: reuse, the cap and its FIFO wait, retiring before the server's
 * Keep-Alive timeout, the stale-connection rules (a zero-bytes or replay-safe call is sent again on a fresh connection,
 * an unsafe one fails typed and is never sent again), and the races between a give-back, a link end and a cancel.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PoolTest {
    @Test
    fun aSecondCallReusesTheIdleConnection() =
        runTest {
            val o = Origin()
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            assertEquals("GET /a HTTP/1.1", link.requestLine())
            link.feed(Origin.ok("one"))
            runCurrent()
            assertEquals("one", first.await().value())
            val second = async { o.get("/b") }
            runCurrent()
            assertEquals("GET /b HTTP/1.1", link.requestLine(), "sent on the same link")
            link.feed(Origin.ok("two"))
            assertEquals("two", second.await().value())
            assertEquals(1, o.net.dials)
            link.assertNothingKept()
        }

    /** What the next give-back runs on the lane, the connection not yet idle: whatever a caller resumed too early does. */
    private class AtGiveBack {
        private var once: () -> Unit = {}

        fun run(block: () -> Unit) {
            once = block
        }

        fun pause(at: Int) {
            if (at != Pool.BEFORE_IDLE) return
            val block = once
            once = {}
            block()
        }
    }

    @Test
    fun aCallMadeAsTheLastOneAnswersFindsItsConnectionIdle() =
        runTest {
            // Forced interleaving: the lane stops just before the connection goes idle while its caller runs on.
            val giveBack = AtGiveBack()
            val o = Origin(pause = giveBack::pause)
            val calls =
                async {
                    val first = o.get("/a").value()
                    first + o.get("/b").value()
                }
            runCurrent()
            val link = o.open()
            link.requestLine()
            giveBack.run { runCurrent() }
            link.feed(Origin.ok("one"))
            runCurrent()
            assertEquals(1, o.net.dials, "the second call takes the connection the first gave back")
            assertEquals("GET /b HTTP/1.1", link.requestLine())
            link.feed(Origin.ok("two"))
            assertEquals("onetwo", calls.await())
        }

    @Test
    fun aClientClosedAsTheLastExchangeEndsClosesThatConnectionToo() =
        runTest {
            // The client stops lending when the lane has decided to keep the connection, and has not said so yet.
            val giveBack = AtGiveBack()
            val o = Origin(pause = giveBack::pause)
            val call = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            val closing = async(start = CoroutineStart.LAZY) { o.http.shutdown() }
            giveBack.run {
                closing.start()
                runCurrent()
            }
            link.feed(Origin.ok("one"))
            runCurrent()
            assertEquals("one", call.await().value())
            assertEquals(0, o.pool.idleCount(), "a closed client keeps no idle connection")
            link.flush()
            assertTrue(link.writtenHex().endsWith("|Finished|"), "the connection said its goodbye: ${link.writtenHex()}")
            link.finish()
            assertSame(ShutdownReport.Clean.Confirmed, closing.await())
        }

    @Test
    fun aClientCutBetweenACallsPermitAndItsConnectionDialsNothing() =
        runTest {
            // Forced interleaving: the whole end runs after the call found the client open, before its connection has a slot.
            lateinit var o: Origin
            var armed = true
            o =
                Origin(pause = { at ->
                    if (at == Pool.AFTER_PERMIT && armed) {
                        armed = false
                        o.pool.cutAll()
                    }
                })
            val call = async { o.get("/a") }
            runCurrent()
            assertEquals(0, o.net.dials, "a client that was cut dials nothing")
            assertIs<RequestNotSent.ClientClosed>(call.await().failure())
            o.pool.awaitPumps()
            assertFalse(o.pool.hasConnections(), "the connection is over")
        }

    @Test
    fun aCallMadeAsOneReadByABlockEndsFindsItsConnectionIdle() =
        runTest {
            val giveBack = AtGiveBack()
            val o = Origin(pause = giveBack::pause)
            val calls =
                async {
                    val ex = o.http.begin(Origin.GET)
                    ex.path("/a")
                    ex.readPieces { it.skip() }.value()
                    o.get("/b").value()
                }
            runCurrent()
            val link = o.open()
            link.requestLine()
            giveBack.run { runCurrent() }
            link.feed(Origin.ok("one"))
            runCurrent()
            assertEquals(1, o.net.dials, "the second call takes the connection the first gave back")
            assertEquals("GET /b HTTP/1.1", link.requestLine())
            link.feed(Origin.ok("two"))
            assertEquals("two", calls.await())
        }

    @Test
    fun theEndOfOneCallNeverEndsTheNextCallsStream() =
        runTest {
            // The same interleaving, the next call a streamed one on the same pooled exchange: were it under way on
            // another connection before the lane finished the first, the first one's end would cut its content.
            val giveBack = AtGiveBack()
            val o = Origin(pause = giveBack::pause)
            val got = StringBuilder()
            val calls =
                async {
                    o.get("/a").value()
                    val ex = o.http.begin(Origin.GET)
                    ex.path("/b")
                    ex.readPieces { got.append(it.readString()) }
                }
            runCurrent()
            val first = o.open()
            var second = first
            first.requestLine()
            val half = "HTTP/1.1 200 OK\r\ncontent-length: 6\r\n\r\nabc"
            giveBack.run {
                runCurrent()
                if (o.net.waiting > 0) {
                    second = o.open()
                    second.feed(half)
                    runCurrent()
                }
            }
            first.feed(Origin.ok("one"))
            runCurrent()
            if (second === first) first.feed(half)
            runCurrent()
            if (calls.isCompleted) fail("answered ${calls.await()} with \"$got\", half of its content")
            second.feed("def")
            calls.await().value()
            assertEquals("abcdef", got.toString())
        }

    @Test
    fun theHostFieldAndThePercentEncodedTargetGoOut() =
        runTest {
            val o = Origin()
            val call =
                async {
                    val ex = o.http.begin(Origin.GET)
                    ex.path("/users/")
                    ex.segment("a b/ü")
                    ex.query("q", "x&y=z")
                    ex.query("n", 7)
                    BuiltRequest(ex).read(Bodies.Text)
                }
            runCurrent()
            val link = o.open()
            val sent = link.written()
            assertEquals("GET /users/a%20b%2F%C3%BC?q=x%26y%3Dz&n=7 HTTP/1.1", sent.substringBefore("\r\n"))
            assertTrue(sent.contains("host: example.test\r\n", ignoreCase = true), sent)
            link.feed(Origin.ok(""))
            assertEquals("", call.await().value())
        }

    @Test
    fun aResponseThatClosesIsNotReused() =
        runTest {
            val o = Origin()
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.feed(Origin.ok("one", "connection: close"))
            assertEquals("one", first.await().value())
            assertTrue(link.isEnded, "the client closed it")
            val second = async { o.get("/b") }
            runCurrent()
            assertEquals(2, o.net.dials, "a closing connection is never lent again")
            o.open().feed(Origin.ok("two"))
            assertEquals("two", second.await().value())
        }

    @Test
    fun aConnectionIsRetiredBeforeTheServersKeepAliveTimeout() =
        runTest {
            val o = Origin()
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.feed(Origin.ok("one", "keep-alive: timeout=5, max=100"))
            first.await().value()
            // 3.9 s idle: inside 5 s less the 1 s margin, reused.
            o.clock.advance(3_900_000_000)
            val second = async { o.get("/b") }
            runCurrent()
            assertEquals(1, o.net.dials)
            link.requestLine()
            link.feed(Origin.ok("two", "keep-alive: timeout=5"))
            second.await().value()
            // 4.1 s idle: past the margin, so it is never lent into the server's close.
            o.clock.advance(4_100_000_000)
            val third = async { o.get("/c") }
            runCurrent()
            assertEquals(2, o.net.dials, "retired before the server's timeout")
            assertEquals("", link.written(), "nothing was sent on the old link")
            o.open().feed(Origin.ok("three"))
            assertEquals("three", third.await().value())
        }

    @Test
    fun anIdleConnectionTheServerClosedIsEvictedBeforeItIsLent() =
        runTest {
            val o = Origin()
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            link.feed(Origin.ok("one"))
            first.await().value()
            link.finish() // the server closes the idle connection; the pump sees it at once
            assertEquals(0, o.pool.idleCount())
            val second = async { o.get("/b") }
            runCurrent()
            assertEquals(2, o.net.dials)
            o.open().feed(Origin.ok("two"))
            assertEquals("two", second.await().value())
        }

    @Test
    fun aSafeCallOnAStaleConnectionIsSentAgainOnAFreshOne() =
        runTest {
            val o = Origin()
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            link.feed(Origin.ok("one"))
            first.await().value()
            val second = async { o.get("/b") }
            runCurrent()
            assertEquals("GET /b HTTP/1.1", link.requestLine())
            link.finish() // the server had closed it as the request went out: no response byte
            runCurrent()
            assertEquals(2, o.net.dials, "a replay-safe call goes again, on a fresh connection")
            val fresh = o.open()
            assertEquals("GET /b HTTP/1.1", fresh.requestLine())
            fresh.feed(Origin.ok("two"))
            assertEquals("two", second.await().value())
        }

    @Test
    fun anUnsafeCallOnAStaleConnectionFailsTypedAndIsNeverSentAgain() =
        runTest {
            val o = Origin()
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            link.feed(Origin.ok("one"))
            first.await().value()
            o.clock.advance(2_000_000_000)
            val post = async { o.post("/pay", "42") }
            runCurrent()
            assertEquals("POST /pay HTTP/1.1", link.requestLine())
            link.finish()
            val cut = assertIs<End.Truncated>(post.await().failure().raw())
            assertEquals(H1Frame.Head, cut.at)
            assertEquals(1, o.net.dials, "never sent again")
            assertEquals(0, o.net.waiting)
        }

    @Test
    fun anIdempotencyKeyMakesAnUnsafeMethodReplaySafe() =
        runTest {
            val o = Origin()
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            link.feed(Origin.ok("one"))
            first.await().value()
            val post = async { o.post("/pay", "42", idempotencyKey = "k-1") }
            runCurrent()
            link.requestLine()
            link.finish()
            runCurrent()
            assertEquals(2, o.net.dials)
            val fresh = o.open()
            assertEquals("POST /pay HTTP/1.1", fresh.requestLine())
            fresh.feed(Origin.ok("paid"))
            assertEquals("paid", post.await().value())
        }

    @Test
    fun aRequestNothingOfWhichWasSentGoesAgainWhateverTheMethod() =
        runTest {
            // Forced interleaving: the server's close lands between the lease and the request (zero bytes flushed).
            lateinit var o: Origin
            var link: com.ditchoom.sansio.testkit.MachineHarness? = null
            var armed = false
            o =
                Origin(pause = { at ->
                    if (at == Pool.AFTER_LEASE && armed) {
                        armed = false
                        link!!.finish()
                    }
                })
            val first = async { o.get("/a") }
            runCurrent()
            link = o.open()
            link.requestLine()
            link.feed(Origin.ok("one"))
            first.await().value()
            armed = true
            val post = async { o.post("/pay", "42") }
            runCurrent()
            assertEquals("", link.written(), "nothing reached the closed connection")
            assertEquals(2, o.net.dials, "zero bytes flushed: sent again even though POST is unsafe")
            val fresh = o.open()
            assertEquals("POST /pay HTTP/1.1", fresh.requestLine())
            fresh.feed(Origin.ok("paid"))
            assertEquals("paid", post.await().value())
        }

    @Test
    fun pastTheCapCallsWaitFirstComeFirstServed() =
        runTest {
            val o = Origin(maxConnections = 1)
            val a = async { o.get("/a") }
            val b = async { o.get("/b") }
            val c = async { o.get("/c") }
            runCurrent()
            assertEquals(1, o.net.dials)
            val link = o.open()
            assertEquals("GET /a HTTP/1.1", link.requestLine())
            link.feed(Origin.ok("a"))
            runCurrent()
            assertEquals("GET /b HTTP/1.1", link.requestLine(), "the first waiter is served first")
            link.feed(Origin.ok("b"))
            runCurrent()
            assertEquals("GET /c HTTP/1.1", link.requestLine())
            link.feed(Origin.ok("c"))
            assertEquals(listOf("a", "b", "c"), listOf(a.await().value(), b.await().value(), c.await().value()))
            assertEquals(1, o.net.dials)
        }

    @Test
    fun aWaiterPastItsWritePolicyFailsBusy() =
        runTest {
            val o = Origin(maxConnections = 1, wait = Deadline.Within(1.seconds))
            val a = async { o.get("/a") }
            val b = async { o.get("/b") }
            runCurrent()
            o.clock.advance((1.seconds + 1.seconds / 1000).inWholeNanoseconds)
            runCurrent()
            assertEquals(HttpBusy.Connections, assertIs<RequestNotSent.AllBusy>(b.await().failure()).what)
            o.open().feed(Origin.ok("a"))
            assertEquals("a", a.await().value())
        }

    @Test
    fun aCancelledCallEndsItsConnectionAndFreesItsPermit() =
        runTest {
            val o = Origin(maxConnections = 1)
            val a = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            a.cancel()
            runCurrent()
            assertTrue(link.isEnded, "a connection with an unread response is never reused")
            val b = async { o.get("/b") }
            runCurrent()
            assertEquals(2, o.net.dials, "the permit came back")
            o.open().feed(Origin.ok("b"))
            assertEquals("b", b.await().value())
        }

    @Test
    fun aCancelRacingTheGiveBackReleasesThePermitOnce() =
        runTest {
            // Forced interleaving: the caller is cancelled after the response ended and before its place is settled, so
            // its cancel retires the connection while the lane is about to give it back.
            var cancel: () -> Unit = {}
            val o = Origin(maxConnections = 1, pause = { at -> if (at == Pool.BEFORE_SETTLE) cancel() })
            val a = async { o.get("/a") }
            cancel = {
                cancel = {}
                a.cancel()
            }
            runCurrent()
            val link = o.open()
            link.feed(Origin.ok("a"))
            runCurrent()
            assertEquals(0, o.pool.lentCount())
            // One permit: two calls now must not both get a connection.
            val b = async { o.get("/b") }
            val c = async { o.get("/c") }
            runCurrent()
            assertTrue(link.isEnded, "the cancel won: the connection with the abandoned exchange is ended")
            assertEquals(1, o.pool.lentCount(), "the permit was released once, not twice")
            assertEquals(1, o.net.waiting)
            val second = o.open()
            second.requestLine()
            second.feed(Origin.ok("b"))
            runCurrent()
            second.requestLine()
            second.feed(Origin.ok("c"))
            assertEquals("b", b.await().value())
            assertEquals("c", c.await().value())
        }

    @Test
    fun anIdleConnectionIsClosedAfterIdleFor() =
        runTest {
            val o = Origin()
            val a = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.feed(Origin.ok("a"))
            a.await().value()
            o.clock.advance(54_000_000_000)
            assertTrue(!link.isEnded)
            o.clock.advance(2_000_000_000)
            assertTrue(link.isEnded, "the reaper closed it on the transport's clock")
            assertEquals(0, o.pool.idleCount())
        }

    @Test
    fun aStatusTheCallDoesNotTakeIsTypedWithItsBody() =
        runTest {
            val o = Origin()
            val a = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.feed("HTTP/1.1 404 Not Found\r\ncontent-length: 7\r\n\r\nmissing")
            val why = a.await()
            assertEquals(
                "404 missing",
                why.fold({ "ok" }, {
                    it as AnsweredNo
                    "${it.status} ${it.evidence.body(Bodies.Text, o.http.buffers).value()}"
                }),
            )
            assertEquals(0, o.held(), "the body is back once it was handled")
            val b = async { o.get("/b") }
            runCurrent()
            link.requestLine()
            link.feed("HTTP/1.1 503 Service Unavailable\r\nretry-after: 7\r\ncontent-length: 0\r\n\r\n")
            val later = assertIs<AnsweredLater>(b.await().failure())
            assertEquals(503, later.status.code)
            assertEquals(7.seconds, assertIs<RetryHint.After>(later.hint).delay)
            assertEquals(1, o.net.dials, "a complete error response leaves the connection reusable")
        }

    @Test
    fun aTruncatedBodyIsInterruptedAndTheConnectionNotReused() =
        runTest {
            val o = Origin()
            val a = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 10\r\n\r\n12345")
            link.finish()
            assertEquals(H1Frame.Content, assertIs<End.Truncated>(a.await().failure().raw()).at)
            val b = async { o.get("/b") }
            runCurrent()
            assertEquals(2, o.net.dials)
            o.open().feed(Origin.ok("b"))
            assertEquals("b", b.await().value())
        }

    @Test
    fun contentInSeveralPiecesIsAssembledAndReleased() =
        runTest {
            val o = Origin()
            val a = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 6\r\n\r\nab")
            link.feed("cd")
            link.feed("ef")
            assertEquals("abcdef", a.await().value())
            link.assertNothingKept()
        }

    @Test
    fun aCallAfterCloseFailsClosed() =
        runTest {
            val o = Origin()
            o.http.endNow()
            assertIs<RequestNotSent.ClientClosed>(o.get("/a").failure())
        }

    @Test
    fun aRepeatedTargetGoesOutAgainAndAChangedMethodOrTargetAsChanged() =
        runTest {
            // The exchange keeps its last head for a call that asks for the same one.
            val o = Origin()
            var link: com.ditchoom.sansio.testkit.MachineHarness? = null
            for (request in listOf("GET /a", "GET /a", "POST /a", "GET /a", "GET /ab", "GET /a")) {
                val path = request.substringAfter(' ')
                val next = async { if (request.startsWith("POST")) o.post(path, "x") else o.get(path) }
                runCurrent()
                val l = link ?: o.open().also { link = it }
                assertEquals("$request HTTP/1.1", l.requestLine())
                l.feed(Origin.ok("1"))
                assertEquals("1", next.await().value())
            }
            assertEquals(1, o.net.dials)
        }

    @Test
    fun anInterceptorThatRunsTheAttemptTwiceSendsTwiceAndAnswersTheSecond() =
        runTest {
            val o = Origin()
            val twice =
                object : Interceptor {
                    override suspend fun <R> intercept(
                        call: CallInfo,
                        attempt: Attempt<R>,
                    ): CallResult<R> {
                        attempt.run().let { }
                        return attempt.run()
                    }
                }
            val http = o.http.intercept(twice)
            val call =
                async {
                    val ex = http.begin(Origin.GET)
                    ex.path("/a")
                    BuiltRequest(ex).read(Bodies.Text)
                }
            runCurrent()
            val link = o.open()
            assertEquals("GET /a HTTP/1.1", link.requestLine())
            link.feed(Origin.ok("one"))
            runCurrent()
            assertEquals("GET /a HTTP/1.1", link.requestLine(), "the second run, on the connection the first gave back")
            link.feed(Origin.ok("two"))
            assertEquals("two", call.await().value())
            link.assertNothingKept()
        }

    /** An error body outlives the connection that carried it, is bounded, and is released with the client. */
    @Test
    fun anErrorBodyIsBoundedOutlivesItsConnectionAndEndsWithTheClient() =
        runTest {
            val o = Origin()
            val long = "x".repeat(100_000)
            val call = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.feed("HTTP/1.1 500 Internal Server Error\r\nconnection: close\r\ncontent-length: ${long.length}\r\n\r\n")
            for (part in long.chunked(20_000)) link.feed(part)
            val why = call.await()
            assertTrue(link.isEnded)
            assertEquals(64L * 1024, o.held())
            o.http.endNow()
            assertEquals(0, o.held())
            why.fold({ error("ok") }, {
                val body = (it as AnsweredNo).evidence
                assertEquals(64 * 1024, body.size)
                assertEquals(OriginalSize.Exactly(long.length.toLong()), body.originalSize)
                assertFailsWith<EvidenceReleased> { body.decodeToString() }
            })
        }

    @Test
    fun contentTheCodecRefusesIsUndecodableWithWhatItThrewAndTheContent() =
        runTest {
            val o = Origin()
            val refused = NotJson()
            val call =
                async {
                    val ex = o.http.begin(Origin.GET)
                    ex.path("/a")
                    BuiltRequest(ex).read<String> { content, _ ->
                        content.readByte()
                        throw refused
                    }
                }
            runCurrent()
            o.open().feed(Origin.ok("<html>"))
            val seen =
                call.await().fold({ "ok" }, {
                    val undecodable = assertIs<Undecodable.WrongFormat>(it)
                    assertSame(refused, undecodable.cause, "the codec's own exception, typed")
                    undecodable.evidence.decodeToString()
                })
            assertEquals("<html>", seen)
        }

    @Test
    fun aDecoderThatFailsOtherwiseIsOurBugNotUndecodableContent() =
        runTest {
            val o = Origin()
            val bug = IllegalStateException("a decoder bug")
            val call =
                async {
                    val ex = o.http.begin(Origin.GET)
                    ex.path("/a")
                    BuiltRequest(ex).read<String> { _, _ -> throw bug }
                }
            runCurrent()
            o.open().feed(Origin.ok("{}"))
            val threw = assertIs<End.Threw>(call.await().failure().raw(), "a bug in the decoder is never the peer's content")
            assertSame(bug, threw.cause)
            assertEquals(0, o.held(), "the content is back")
        }

    @Test
    fun anErrorBodyTheCodecRefusesIsUndecodableAndOneThatFailsOtherwiseIsThrew() =
        runTest {
            val o = Origin()
            val a = async { o.get("/a") }
            runCurrent()
            o.open().feed("HTTP/1.1 404 Not Found\r\ncontent-length: 7\r\n\r\nmissing")
            val refused = NotJson()
            val bug = IllegalStateException("a decoder bug")
            a.await().fold({ fail("a 404 is not the call's success") }, {
                val body = (it as AnsweredNo).evidence
                val refuses = BodyDecoder<String> { _, _ -> throw refused }
                val undecodable = assertIs<Undecodable.WrongFormat>(body.body(refuses, o.http.buffers).failure())
                assertSame(refused, undecodable.cause)
                assertSame(
                    bug,
                    assertIs<End.Threw>(
                        body
                            .body(
                                BodyDecoder<String> {
                                    _,
                                    _,
                                    ->
                                    throw bug
                                },
                                o.http.buffers,
                            ).failure()
                            .raw(),
                    ).cause,
                )
            })
        }

    /** How a JSON codec refuses content: kotlinx-serialization's SerializationException is an IllegalArgumentException. */
    private class NotJson : IllegalArgumentException("not JSON")

    /** What a caller writes: no `else`, whichever leaves it names. */
    private fun shown(result: Outcome<String, Failure>): String =
        result.fold(
            ok = { it },
            no = { why ->
                when (val kind = why.kind) {
                    is FailureKind.Offline, is FailureKind.NoConnection -> if (why is NotProcessed) "not processed" else "offline: $why"
                    is FailureKind.TooSlow -> "silent: $why"
                    is FailureKind.Busy -> "busy, ${kind.wait}"
                    is FailureKind.NotSecure, is FailureKind.NeedsUser -> "elsewhere: $why"
                    is FailureKind.Declined -> "refused: $why"
                    is FailureKind.PeerBroken, is FailureKind.WrongCall, is FailureKind.Unexpected -> "never: $why"
                    is FailureKind.Stopped -> "cut: $why"
                }
            },
        )

    @Test
    fun aCallerBranchesOnAFailureExhaustively() =
        runTest {
            val o = Origin()
            val call = async { o.get("/a") }
            runCurrent()
            o.open().feed("HTTP/1.1 429 Too Many Requests\r\nretry-after: Wed, 21 Oct 2026 07:28:00 GMT\r\ncontent-length: 0\r\n\r\n")
            assertEquals("busy, Unstated", shown(call.await()))
        }
}
