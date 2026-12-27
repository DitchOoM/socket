package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.http.Method
import com.ditchoom.http.Url
import com.ditchoom.http.api.HttpResult
import com.ditchoom.sansio.testkit.Lending
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * As [ClientGetAllocationTest], for a call whose states an application follows. A class of its own: the compiler that has seen a followed call
 * leaves more in the ones nobody follows, whose figure is theirs alone.
 */
class FollowedCallAllocationTest {
    private var answered = 0
    private val completion =
        object : Continuation<Any?> {
            override val context: CoroutineContext get() = EmptyCoroutineContext

            override fun resumeWith(result: Result<Any?>) {
                check(result.getOrThrow() is HttpResult.Success<*>) { "$result" }
                answered++
            }
        }
    private val rig = ClientRig()
    private val http = rig.http

    @AfterTest
    fun close() = runBlocking { rig.cut() }.let { }

    private fun perCall(
        call: suspend () -> Any?,
        answer: () -> Unit,
    ): Long {
        fun one() {
            call.startCoroutine(completion)
            answer()
        }
        repeat(WARM_UP * PER_ROUND) { one() }
        return AllocationWindows.smallestOf(ROUNDS) { repeat(PER_ROUND) { one() } } / PER_ROUND
    }

    private fun bare(): Long {
        val nothing: suspend () -> Any? = { DONE }
        return perCall(nothing) {}
    }

    private fun report(
        what: String,
        bytes: Long,
    ) {
        val c1 = C1_ONLY
        println("ALLOC $what (${if (c1) "C1" else "C2"}, min of $ROUNDS rounds of $PER_ROUND): $bytes B")
    }

    /** What following a call's states adds: its counters and its [CallProgress] once, and nothing for each state that is told. */
    @Test
    fun aFollowedGet() {
        val request = HttpRequest.of(Method.Get, Url("http://plain.test/a"))
        var told = 0
        val track = CallTracking.Default.onState { _, _ -> told++ }
        var calls = 0
        val call: suspend () -> Any? = {
            calls++
            http.send(request, Bodies.Discard, track)
        }
        val response: ReadBuffer = "HTTP/1.1 200 OK\r\ncontent-type: text/plain\r\ncontent-length: 2\r\n\r\nhi".toReadBuffer()
        call.startCoroutine(completion)
        val link: MachineHarness = rig.link(ClientRig.PLAIN)
        link.lending = Lending.Unchecked
        link.feed(response)
        val bytes =
            perCall(call) {
                response.position(0)
                link.feed(response)
                link.discardOutput()
            } - bare()
        report("GET whose states are followed, HTTP/1.1", bytes)
        assertEquals(4 * calls + 1, told, "queued, asked, answered and completed, and the first one's dial")
        assertTrue(bytes <= FOLLOWED, "$bytes B > $FOLLOWED B")
    }

    private companion object {
        val DONE = HttpResult.success(Unit)
        const val WARM_UP = 10
        const val ROUNDS = 6
        const val PER_ROUND = 2_000

        /**
         * The 216 B of a small GET over HTTP/1.1, and once for the call: the two counters an app that follows a transfer has always paid for, the
         * call's [CallProgress] with its atomics, and how it ended. No state adds anything of its own. C1's figure; C2 leaves 800 B. It was
         * 1,120 B while each number of a counter was an object.
         */
        const val FOLLOWED = 880L

        val C1_ONLY = "-XX:TieredStopAtLevel=1" in ManagementFactory.getRuntimeMXBean().inputArguments
    }
}
