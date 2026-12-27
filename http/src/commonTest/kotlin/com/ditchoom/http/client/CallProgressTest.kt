package com.ditchoom.http.client

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Status
import com.ditchoom.http.api.HttpResult
import com.ditchoom.outcome.End
import com.ditchoom.sansio.TransferCallback
import com.ditchoom.sansio.TransferState
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds

/** The states of one call as its connection and its caller write them, without a client: who may say what, and what is told. */
class CallProgressTest {
    private val clock = VirtualClock()
    private val told = ArrayList<CallState>()

    private fun call(change: CallChange = CallChange { _, state -> told.add(state) }): CallProgress {
        val counts = CallMeter()
        return CallProgress(clock, change, counts.upload, counts.download).also { it.begins() }
    }

    private fun CallProgress.onHttp2(): Int {
        placed(HttpVersion.Http2, streams = true, sends = false)
        return stamp()
    }

    @Test
    fun whatAnAttemptThatWasLeftStillSaysIsNotTheCalls() {
        val call = call()
        val first = call.onHttp2()
        call.started(first, sends = false)
        // An interceptor's limit left it, while the connection was about to say that the head came.
        call.waits(CallWord.CONNECTING)
        call.head(first, stops = false)
        assertSame(CallState.InFlight.Connecting.Dialling, call.state)
        assertSame(CallConnection.None, call.connection)
        val second = call.onHttp2()
        call.head(first, stops = false)
        call.requestLeft(first)
        assertSame(CallState.Queued.ForStream, call.state)
        call.started(second, sends = false)
        assertSame(CallState.InFlight.AwaitingResponse.Head, call.state)
        assertEquals(2, call.attempts)
    }

    @Test
    fun theFirstEndIsTheCalls() {
        val left = call()
        left.cancelled()
        left.answered(HttpResult.Success("late", Status.Ok))
        left.waits(CallWord.CONNECTING)
        assertSame(CallState.Ended.Cancelled, left.state)
        val answered = call()
        answered.answered(HttpResult.Success("whole", Status.Ok))
        answered.cancelled()
        assertIs<CallState.Ended.Completed>(answered.state)
        val threw = call()
        threw.threw(IllegalStateException("the app's own"))
        threw.cancelled()
        assertIs<CallState.Ended.Threw>(threw.state)
        assertEquals(1, told.count { it === CallState.Ended.Cancelled })
        assertEquals(1, told.count { it is CallState.Ended.Completed })
    }

    @Test
    fun aChangeMadeWhileTheCallbackRunsIsToldAfterIt() {
        var depth = 0
        var deepest = 0
        val call =
            call { call, state ->
                deepest = maxOf(deepest, ++depth)
                told.add(state)
                // Another thread, or this one, goes on inside the callback: two steps, of which the newest is told.
                if (state === CallState.Queued.ForStream) {
                    call.started(call.stamp(), sends = true)
                    call.cancelled()
                }
                depth--
            }
        call.onHttp2().let { }
        assertEquals(1, deepest, "never two at a time")
        assertEquals(listOf(CallState.Queued.ForApp, CallState.Queued.ForStream, CallState.Ended.Cancelled), told.toList())
        assertSame(TransferCallback.Done, call.callback)
    }

    @Test
    fun numbersTooBigForTheWordStayAtTheirMostAndHarmNothingBesideThem() {
        val call = call()
        repeat(CallWord.MOST_ATTEMPTS + 10) { call.onHttp2().let { } }
        assertEquals(CallWord.MOST_ATTEMPTS, call.attempts)
        val left = call.stamp()
        val now = call.onHttp2()
        call.started(left, sends = false)
        assertSame(
            CallState.Queued.ForStream,
            call.state,
            "the attempts stand still, and one that was left is told from the next all the same",
        )
        clock.advance(400.days.inWholeNanoseconds)
        call.started(now, sends = false)
        assertSame(CallState.InFlight.AwaitingResponse.Head, call.state)
        assertEquals(CallWord.MOST_ATTEMPTS, call.attempts)
        assertEquals(400.days, call.elapsed)
        assertTrue(call.stateSince in 254.days..255.days)
        assertEquals(HttpVersion.Http2, assertIs<CallConnection.Reused>(call.connection).version)
    }

    @Test
    fun bytesThatComeWhileTheCallbackRunsAreCountedAfterItAndNoneAfterTheEnd() {
        val meter = CallMeter()
        var depth = 0
        val seen = ArrayList<Long>()
        meter.download
            .onChange {
                assertEquals(1, ++depth, "never two at a time")
                seen.add(it.received.inWholeBytes)
                if (seen.size == 1) {
                    meter.received(2)
                    meter.received(3)
                    meter.over(End.WeFinished)
                    meter.received(100)
                }
                depth--
            }.let { }
        meter.received(1)
        assertEquals(listOf(1L, 6L), seen.toList())
        assertIs<TransferState.Over>(meter.download.state)
    }

    @Test
    fun timeAttemptsAndConnectionStayExactForLongCalls() {
        val call = call()
        clock.advance(100.days.inWholeNanoseconds)
        repeat(10) { call.onHttp2().let { } }
        clock.advance(100.days.inWholeNanoseconds)
        call.placed(HttpVersion.Http3, streams = true, sends = true)
        assertEquals(200.days, call.stateSince)
        clock.advance(5.milliseconds.inWholeNanoseconds)
        assertEquals(200.days + 5.milliseconds, call.elapsed)
        assertEquals(11, call.attempts)
        assertEquals(HttpVersion.Http3, assertIs<CallConnection.Reused>(call.connection).version)
    }
}
