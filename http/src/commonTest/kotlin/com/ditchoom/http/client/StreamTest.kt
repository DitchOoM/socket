package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.http.HttpFailure
import com.ditchoom.http.Phase
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.RetryPolicy
import com.ditchoom.sansio.call.retry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A streamed response body over HTTP/1.1: each piece reaches the handler as it arrives, without a copy, and is released
 * when the handler returns, so a slow handler holds the connection's bytes and the link's bound stops the reads; a
 * handler that throws or a caller cancelled mid-body releases everything and ends the connection.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StreamTest {
    private class Boom : RuntimeException()

    private fun bytes(n: Int): ReadBuffer {
        val b = BufferFactory.managed().allocate(n)
        repeat(n) { b.writeByte('x'.code.toByte()) }
        b.resetForRead()
        return b
    }

    private suspend fun Origin.stream(
        path: String,
        through: Http = http,
        each: FlowCollector<ReadBuffer>,
    ): HttpResult<Unit> {
        val ex = through.begin(Origin.GET)
        ex.path(path)
        return ex.receiveEach(each)
    }

    @Test
    fun eachPieceReachesTheHandlerAsItArrivesAndTheConnectionIsReused() =
        runTest {
            val o = Origin()
            val seen = ArrayList<String>()
            val call = async { o.stream("/a") { chunk -> seen.add(chunk.readString(chunk.remaining())) } }
            runCurrent()
            val link = o.open()
            assertEquals("GET /a HTTP/1.1", link.requestLine())
            link.feed("HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n5\r\nhello\r\n")
            runCurrent()
            assertEquals(listOf("hello"), seen, "the first piece is handed over before the rest arrives")
            link.feed("6\r\n world\r\n0\r\n\r\n")
            assertIs<CallResult.Ok<Unit>>(call.await())
            assertEquals(listOf("hello", " world"), seen)
            link.assertNothingKept()
            val next = async { o.get("/b") }
            runCurrent()
            assertEquals("GET /b HTTP/1.1", link.requestLine(), "a body read whole leaves the connection reusable")
            link.feed(Origin.ok("two"))
            assertEquals("two", (next.await() as CallResult.Ok).value)
            assertEquals(1, o.net.dials)
        }

    @Test
    fun aSlowHandlerHoldsTheLinksBytesSoItsBoundStopsTheReads() =
        runTest {
            val o = Origin()
            // The scripted link is one flat buffer, not a pump's ring of chunks: it compacts only once nothing is held, so
            // the pump's bound modelled here is half of it (less the head), and two of its waves fit between compactions.
            val bound = (64 * 1024 - 1024) / 2
            val piece = bound / 4
            val total = 32 * piece
            var got = 0
            val call =
                async {
                    o.stream("/big") { chunk ->
                        got += chunk.remaining()
                        chunk.position(chunk.limit())
                        delay(1)
                    }
                }
            runCurrent()
            val link = o.open()
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: $total\r\n\r\n")
            runCurrent()
            // The pump's rule: it reads only while what it holds for the machine leaves room for a read; once stopped,
            // this one waits for the handler to let go of everything (the flat buffer's compaction).
            var sent = 0
            var stalls = 0
            while (sent < total) {
                if (link.held + piece <= bound) {
                    link.feed(bytes(piece))
                    sent += piece
                    runCurrent()
                    continue
                }
                stalls++
                assertTrue(link.held > bound - piece, "stopped only at the bound: ${link.held} held")
                while (link.held > 0) {
                    advanceTimeBy(1)
                    runCurrent()
                }
            }
            while (!call.isCompleted) {
                advanceTimeBy(1)
                runCurrent()
            }
            assertIs<CallResult.Ok<Unit>>(call.await())
            assertEquals(total, got)
            assertTrue(stalls > 0, "the handler's pace stopped the reads: the pieces it had not finished were still held")
            assertTrue(link.heldHighWater <= bound, "held ${link.heldHighWater} > the bound $bound")
            assertTrue(link.heldHighWater > bound - piece, "the pieces queued for the slow handler filled the bound")
            link.assertNothingKept()
        }

    @Test
    fun aHandlerThatThrowsHasItsOwnExceptionRethrownItsPiecesReleasedAndTheConnectionEnded() =
        runTest {
            val o = Origin()
            val boom = Boom()
            var calls = 0
            val call =
                async {
                    runCatching {
                        o.stream("/a") {
                            calls++
                            throw boom
                        }
                    }
                }
            runCurrent()
            val link = o.open()
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 30\r\n\r\n")
            link.feed("0123456789")
            link.feed("0123456789")
            assertSame(boom, call.await().exceptionOrNull(), "the handler's own exception, unchanged, as from Flow.collect")
            assertEquals(1, calls, "the stream stops at the throw")
            runCurrent()
            assertEquals(0, link.keptOutstanding, "the piece the handler threw on and the one queued behind it are released")
            assertTrue(link.isEnded, "a connection with unread content is ended, never reused")
            val next = async { o.get("/b") }
            runCurrent()
            assertEquals(2, o.net.dials)
            o.open().feed(Origin.ok("two"))
            assertIs<CallResult.Ok<String>>(next.await())
        }

    @Test
    fun aHandlerThatThrowsOnTheLastPieceIsRethrownAndLeavesTheConnectionAndExchangeReusable() =
        runTest {
            val o = Origin()
            val boom = Boom()
            val first = o.http.begin(Origin.GET)
            first.path("/a")
            val call = async { runCatching { first.receiveEach { throw boom } } }
            runCurrent()
            val link = o.open()
            assertEquals("GET /a HTTP/1.1", link.requestLine())
            link.feed(Origin.ok("0123456789"))
            assertSame(boom, call.await().exceptionOrNull())
            assertEquals(0, link.keptOutstanding)
            // The content was read whole: the connection is reused, and the exchange went back to its pool.
            val again = o.http.begin(Origin.GET)
            assertSame(first, again)
            again.path("/b")
            val next = async { again.receive(Bodies.Text) }
            runCurrent()
            assertEquals("GET /b HTTP/1.1", link.requestLine())
            link.feed(Origin.ok("two"))
            assertEquals("two", assertIs<CallResult.Ok<String>>(next.await()).value)
            assertEquals(1, o.net.dials)
            link.assertNothingKept()
        }

    @Test
    fun aCallerCancelledMidBodyReleasesEveryPiece() =
        runTest {
            val o = Origin()
            var calls = 0
            val call =
                async {
                    o.stream("/a") {
                        calls++
                        awaitCancellation()
                    }
                }
            runCurrent()
            val link = o.open()
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 100\r\n\r\n")
            repeat(3) { link.feed("0123456789") }
            runCurrent()
            assertEquals(1, calls)
            assertEquals(3, link.keptOutstanding, "one piece in the handler, two queued behind it")
            call.cancel()
            runCurrent()
            assertEquals(0, link.keptOutstanding, "every piece released")
            assertTrue(link.isEnded, "the connection is ended")
            assertEquals(0, o.pool.lentCount(), "and its permit given back")
        }

    @Test
    fun aCallerWaitingForThePieceIsCancelledAtOnce() =
        runTest {
            val o = Origin()
            val call = async { o.stream("/a") { } }
            runCurrent()
            val link = o.open()
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 100\r\n\r\n")
            link.feed("0123456789")
            runCurrent()
            call.cancel()
            runCurrent()
            assertTrue(call.isCancelled, "the wait for the next piece ends with the caller")
            assertTrue(link.isEnded)
            assertEquals(0, link.keptOutstanding)
        }

    @Test
    fun aCallerCancelledAsItsHeadResumesItReleasesWhatTheLaneAlreadyQueued() =
        runTest {
            val o = Origin()
            var calls = 0
            val call = async { o.stream("/a") { calls++ } }
            runCurrent()
            val link = o.open()
            // The head resumes the caller and a piece is queued for it; the cancel lands before the caller runs.
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 100\r\n\r\n0123456789")
            assertEquals(1, link.keptOutstanding)
            call.cancel()
            runCurrent()
            assertTrue(call.isCancelled)
            assertEquals(0, calls)
            assertEquals(0, link.keptOutstanding, "the queued piece is released")
            assertTrue(link.isEnded, "the connection is ended")
            assertEquals(0, o.pool.lentCount())
        }

    @Test
    fun aStatusTheCallDoesNotTakeIsAFailureWithItsBodyAndTheHandlerNeverRuns() =
        runTest {
            val o = Origin()
            var calls = 0
            val call = async { o.stream("/a") { calls++ } }
            runCurrent()
            val link = o.open()
            link.feed("HTTP/1.1 404 Not Found\r\ncontent-length: 4\r\n\r\nnope")
            val failure = assertIs<HttpFailure.Rejected.Refused>(assertIs<CallResult.Failed<HttpFailure>>(call.await()).failure)
            assertEquals(404, failure.status.code)
            assertEquals("nope", failure.content.readString(failure.content.remaining()))
            assertEquals(0, calls)
            link.assertNothingKept()
        }

    @Test
    fun aBodyCutMidStreamIsInterruptedAndNeverSentAgainEvenWhenReplaySafe() =
        runTest {
            val o = Origin()
            val http = o.http.around(retry(RetryPolicy.Default, o.clock))
            var got = 0
            val call =
                async {
                    o.stream("/a", http) { chunk ->
                        got += chunk.remaining()
                        chunk.position(chunk.limit())
                    }
                }
            runCurrent()
            val link = o.open()
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 100\r\n\r\n0123456789")
            runCurrent()
            link.lose()
            runCurrent()
            o.clock.advance(60_000 * MILLI)
            runCurrent()
            val failure = assertIs<CallResult.Failed<HttpFailure>>(call.await()).failure
            val cut = assertIs<HttpFailure.Unavailable.Interrupted>(failure)
            assertEquals(Phase.ResponseBody, cut.phase)
            assertEquals(10, got)
            assertEquals(1, o.net.dials, "pieces already handed over are never handed over twice")
            link.assertNothingKept()
        }

    @Test
    fun aHeadOrEmptySuccessEndsWithoutRunningTheHandler() =
        runTest {
            val o = Origin()
            var calls = 0
            val call = async { o.stream("/a") { calls++ } }
            runCurrent()
            o.open().feed("HTTP/1.1 204 No Content\r\n\r\n")
            assertIs<CallResult.Ok<Unit>>(call.await())
            assertEquals(0, calls)
        }

    private companion object {
        const val MILLI = 1_000_000L
    }
}
