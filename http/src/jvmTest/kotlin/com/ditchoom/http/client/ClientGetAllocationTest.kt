package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.http.Url
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.io.readEach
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
        link.lending = Lending.Unchecked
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

    /** The call most people write: a block that reads the answer where it lies. */
    @Test
    fun aSmallGetReadByABlock() {
        val url = Url("http://plain.test/a")
        val call: suspend () -> Any? = {
            http.get(url) {
                var bytes = 0
                body.readEach {
                    bytes += remaining
                    skip()
                }
                check(bytes == 2)
            }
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
        report("GET read by a block, HTTP/1.1", bytes)
        assertEquals(1, rig.net(ClientRig.PLAIN).dials)
        val most = if ("-XX:TieredStopAtLevel=1" in ManagementFactory.getRuntimeMXBean().inputArguments) HTTP11_BLOCK_C1 else HTTP11_BLOCK
        assertTrue(bytes <= most, "$bytes B > $most B")
    }

    @Test
    fun aSmallGetOfATextUrl() {
        val call: suspend () -> Any? = { http.get("http://plain.test/a", Bodies.Discard) }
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
        report("GET of a text URL, HTTP/1.1", bytes)
        assertTrue(bytes <= HTTP11_TEXT, "$bytes B > $HTTP11_TEXT B")
    }

    @Test
    fun aSmallGetOverHttp2() {
        val url = Url("https://a.test/a")
        val call: suspend () -> Any? = { http.get(url, Bodies.Discard) }
        call.startCoroutine(completion)
        val link = rig.link(ClientRig.A)
        link.lending = Lending.Unchecked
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

        /**
         * A bound, because C2 removes some of it or not as it warms (320 to 424 B). With C2 off it is always 480 B: the frame of the wait
         * for the head and of the block's own function, the wait (as in [HTTP11]), the response lent (`LentResponse`, 32 B), the `Success`
         * (24 B), and a slice of the content (88 B), of whose chunk the link keeps a share.
         */
        const val HTTP11_BLOCK = 424L
        const val HTTP11_BLOCK_C1 = 480L

        /**
         * The call's one frame (`whole`, 88 B); the wait for the answer: its continuation (48 B), the handler of a cancel (16 B) and its
         * completed state (32 B); the `Success` the caller gets (24 B); and 8 B by which this test's lambda is larger than the empty one it
         * is compared with. Nothing of the pool, the request, the head, the content or the connection.
         */
        const val HTTP11 = 216L

        /** As over HTTP/1.1, and the call on a shared connection: the pool's side (40 B), its two words (32 B) and its link (16 B), the stream's side (56 B). */
        const val HTTP2 = HTTP11 + 144L

        /**
         * As over HTTP/1.1, and the URL parsed from its text (912 B: the text's parts, the host's labels, the origin and the URL). C1's figure;
         * C2 removes some of it. A call made often keeps its [Url].
         */
        const val HTTP11_TEXT = 1_128L
    }
}
