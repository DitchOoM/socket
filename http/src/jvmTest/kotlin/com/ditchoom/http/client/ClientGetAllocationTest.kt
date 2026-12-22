package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.http.Url
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.h2.client.Http2Peer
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

/**
 * What one small GET of the public client allocates once warm, on one thread: the call, its request on the connection, the response's head
 * and content, the decoder, the result, the connection given back. Exact, in both compilers (`jvmAllocationC1Test` runs it with C2 off).
 */
class ClientGetAllocationTest {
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
        return (0 until ROUNDS).minOf { AllocationWindows.bytesOf { repeat(PER_ROUND) { one() } } / PER_ROUND }
    }

    private fun bare(): Long {
        val nothing: suspend () -> Any? = { DONE }
        return perCall(nothing) {}
    }

    private fun report(
        what: String,
        bytes: Long,
    ) {
        val c1 = "-XX:TieredStopAtLevel=1" in ManagementFactory.getRuntimeMXBean().inputArguments
        println("ALLOC $what (${if (c1) "C1" else "C2"}, min of $ROUNDS rounds of $PER_ROUND): $bytes B")
    }

    @Test
    fun aSmallGetOverHttp11() {
        val url = Url("http://plain.test/a")
        val call: suspend () -> Any? = { http.get(url, Bodies.Discard) }
        val response: ReadBuffer = "HTTP/1.1 200 OK\r\ncontent-type: text/plain\r\ncontent-length: 2\r\n\r\nhi".toReadBuffer()
        call.startCoroutine(completion)
        val link: MachineHarness = rig.link(ClientRig.PLAIN)
        link.feed(response)
        val bytes =
            perCall(call) {
                response.position(0)
                link.feed(response)
                link.discardOutput()
            } - bare()
        report("GET, HTTP/1.1", bytes)
        assertEquals(1, rig.net(ClientRig.PLAIN).dials)
        assertEquals(HTTP11, bytes)
    }

    @Test
    fun aSmallGetOfATextUrl() {
        val call: suspend () -> Any? = { http.get("http://plain.test/a", Bodies.Discard) }
        val response: ReadBuffer = "HTTP/1.1 200 OK\r\ncontent-type: text/plain\r\ncontent-length: 2\r\n\r\nhi".toReadBuffer()
        call.startCoroutine(completion)
        val link: MachineHarness = rig.link(ClientRig.PLAIN)
        link.feed(response)
        val bytes =
            perCall(call) {
                response.position(0)
                link.feed(response)
                link.discardOutput()
            } - bare()
        report("GET of a text URL, HTTP/1.1", bytes)
        assertEquals(HTTP11_TEXT, bytes)
    }

    @Test
    fun aSmallGetOverHttp2() {
        val url = Url("https://a.test/a")
        val call: suspend () -> Any? = { http.get(url, Bodies.Discard) }
        call.startCoroutine(completion)
        val link = rig.link(ClientRig.A)
        val peer = Http2Peer(link)
        peer.hello()
        // Every call is the next stream: each answer is built before the rounds are measured.
        val calls = (WARM_UP + ROUNDS) * PER_ROUND + 1
        val answers = Array(calls) { peer.response(2 * it + 1, 2) }
        var next = 0
        peer.feed(answers[next++])
        val bytes =
            perCall(call) {
                peer.feed(answers[next++])
                peer.discard()
            } - bare()
        report("GET, HTTP/2", bytes)
        assertEquals(1, rig.net(ClientRig.A).dials)
        assertEquals(HTTP2, bytes)
    }

    private companion object {
        val DONE = HttpResult.success(Unit)
        const val WARM_UP = 10
        const val ROUNDS = 6
        const val PER_ROUND = 2_000
        const val HTTP11 = 0L
        const val HTTP11_TEXT = 0L
        const val HTTP2 = 0L
    }
}
