package com.ditchoom.http.client

import com.ditchoom.sansio.call.CallResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A decoded call ([Exchange.receive]) whose caller is cancelled releases the content it was handed exactly once,
 * wherever the cancel lands: while it waits (the lane releases what it holds), or as the lane's answer resumes it (the
 * caller does). The link's ledger of kept slices is the count of what is not released; a slice left held shrinks the
 * pooled connection's bound for good.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReceiveCancelTest {
    @Test
    fun aCallerCancelledAsTheAnswerResumesItReleasesTheContentAndTheConnectionKeepsItsWholeBound() =
        runTest {
            val o = Origin()
            val call = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            assertEquals("GET /a HTTP/1.1", link.requestLine())
            // The whole response in one turn: the lane keeps its piece, answers, and resumes the caller; the cancel
            // lands before the caller runs.
            link.feed(Origin.ok("0123456789"))
            assertEquals(1, link.keptOutstanding, "the content is held for the caller")
            call.cancel()
            runCurrent()
            assertTrue(call.isCancelled)
            assertEquals(0, link.keptOutstanding, "the content handed to the cancelled caller is released")
            assertEquals(0L, link.held)

            // The connection was given back whole: the next exchange on it may fill the link's entire bound.
            val next = async { o.get("/b") }
            runCurrent()
            assertEquals("GET /b HTTP/1.1", link.requestLine(), "the same connection, reused")
            val head = "HTTP/1.1 200 OK\r\ncontent-length: "
            var body = 0
            while (head.length + body.toString().length + 4 + body < link.holdBound) body++
            link.feed(Origin.ok("x".repeat(body)))
            assertEquals(body, assertIs<CallResult.Ok<String>>(next.await()).value.length)
            assertEquals(1, o.net.dials)
            link.assertNothingKept()
        }

    @Test
    fun aCallerCancelledAsTheLaneStoresTheFirstPieceStillHasItReleasedOnce() =
        runTest {
            // Forced interleaving: the cancel's handler runs on the lane's turn, between the lane taking the piece and
            // storing it as the content; the place is not yet settled, so the abandon wins it.
            var cancel: () -> Unit = {}
            val o = Origin(pause = { at -> if (at == Pool.BEFORE_HOLD) cancel() })
            val call = async { o.get("/a") }
            cancel = {
                cancel = {}
                call.cancel()
            }
            runCurrent()
            val link = o.open()
            link.feed(Origin.ok("0123456789"))
            runCurrent()
            assertTrue(call.isCancelled)
            assertEquals(0, link.keptOutstanding, "the piece stored after the caller left is released")
            assertEquals(0L, link.held)
            assertTrue(link.isEnded, "the connection the abandoned exchange was on is ended")
            assertEquals(0, o.pool.lentCount())
        }

    @Test
    fun aCallerCancelledAsTheLaneSettlesStillHasTheContentReleasedOnce() =
        runTest {
            var cancel: () -> Unit = {}
            val o = Origin(pause = { at -> if (at == Pool.BEFORE_SETTLE) cancel() })
            val call = async { o.get("/a") }
            cancel = {
                cancel = {}
                call.cancel()
            }
            runCurrent()
            val link = o.open()
            link.feed(Origin.ok("0123456789"))
            runCurrent()
            assertTrue(call.isCancelled)
            assertEquals(0, link.keptOutstanding, "the content of a response the caller left at its end is released")
            assertEquals(0, o.pool.lentCount())
        }

    @Test
    fun aCallerCancelledWhileItWaitsLeavesTheLaneToReleaseWhatItHolds() =
        runTest {
            val o = Origin()
            val call = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 10\r\n\r\n01234")
            assertEquals(1, link.keptOutstanding)
            call.cancel()
            runCurrent()
            assertTrue(call.isCancelled)
            assertEquals(0, link.keptOutstanding, "the half-read content is released")
            assertTrue(link.isEnded, "a connection with unread content is ended")
            assertEquals(0, o.pool.lentCount())
        }
}
