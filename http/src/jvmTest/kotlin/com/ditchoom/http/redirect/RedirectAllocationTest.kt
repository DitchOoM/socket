package com.ditchoom.http.redirect

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.RedirectContent
import com.ditchoom.http.RedirectFollower
import com.ditchoom.http.RedirectHop
import com.ditchoom.http.RedirectReply
import com.ditchoom.http.RedirectReplyBase
import com.ditchoom.http.RedirectRequest
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Fields
import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * What the redirect follower adds to a call whose first answer is no redirect: one status check, and the continuation every suspend
 * call has. The reply is the hop's own object, returned as it came.
 */
class RedirectAllocationTest {
    private class Plain : RedirectReplyBase() {
        override val head = ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)

        override suspend fun discardContent(bound: ByteCount) = Unit

        override fun releaseResponse() = Unit
    }

    @Test
    fun aCallThatIsNoRedirectCostsOnlyTheFollowersContinuation() =
        runBlocking {
            val reply: RedirectReply = Plain()
            val answer = Outcome.ok(reply)
            val hop = RedirectHop { answer }
            val follower = RedirectFollower({ Outcome.ok(hop) }, BufferFactory.Default, NoClock)
            val request = RedirectRequest(Method.Get, Url("https://example.test/x"), FieldList(BufferFactory.Default), RedirectContent.None)
            var seen = 0

            suspend fun direct() {
                hop.send(request).fold({ seen++ }, { error("$it") })
            }

            suspend fun followed() {
                follower.send(request).fold({ assertSame(reply, it) }, { error("$it") })
            }
            repeat(WARM_UP) {
                direct()
                followed()
            }
            // A checked warm-up: the code under test is compiled when other tasks share the machine only after more calls than a fixed
            // count gives it, and a window measured before that counts the interpreter's and the first compile's allocations. Measure
            // the smallest of several windows round after round until two rounds in a row show exactly what the follower adds.
            val expected = extraBytesPerCall * CALLS
            var base = 0L
            var through = 0L
            var settled = 0
            var rounds = 0
            while (settled < SETTLED_ROUNDS && rounds < MAX_ROUNDS) {
                base = best { direct() }
                through = best { followed() }
                settled = if (through - base == expected) settled + 1 else 0
                rounds++
            }
            println("[redirect] direct $base B and through the follower $through B over $CALLS calls, $rounds rounds")
            assertEquals(expected, through - base, "the follower adds its continuation and nothing else (after $rounds rounds)")
        }

    private suspend inline fun best(call: suspend () -> Unit): Long {
        var best = Long.MAX_VALUE
        repeat(AllocationWindows.WINDOWS) {
            val before = AllocationWindows.allocatedBytes()
            repeat(CALLS) { call() }
            best = minOf(best, AllocationWindows.allocatedBytes() - before)
        }
        return best
    }

    /** C2 sees through the two boxed outcomes a suspend call returns; C1 (`jvmAllocationC1Test`) allocates each, 16 B. */
    private val extraBytesPerCall: Long =
        if (ManagementFactory.getRuntimeMXBean().inputArguments.any { it == "-XX:TieredStopAtLevel=1" }) {
            FOLLOWER_FRAME_BYTES + 2 * BOXED_OUTCOME_BYTES
        } else {
            FOLLOWER_FRAME_BYTES
        }

    private companion object {
        const val WARM_UP = 20_000
        const val CALLS = 1_000
        const val SETTLED_ROUNDS = 2
        const val MAX_ROUNDS = 60

        /** The follower's own suspend frame (JVM, 48 B); an answer that is no redirect allocates nothing else. */
        const val FOLLOWER_FRAME_BYTES = 48L
        const val BOXED_OUTCOME_BYTES = 16L
    }
}

private object NoClock : com.ditchoom.sansio.Clock {
    override fun now() = com.ditchoom.sansio.Nanos(0)

    override suspend fun sleepUntil(time: com.ditchoom.sansio.Nanos) {}
}
