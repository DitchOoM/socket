package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.http.Url
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.whole.CompressedAnswerSuite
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

    /** An answer of [size] unpacked bytes that came packed, over HTTP/1.1, through a client whose memory is a pool, as an app's is. */
    private fun packed(
        size: Int,
        byBlock: Boolean,
    ): Long {
        val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = BufferFactory.managed())
        val pooled = ClientRig(memory = pool)
        val url = Url("http://plain.test/a")
        val whole: suspend () -> Any? = { pooled.http.get(url, Unpacked) }
        val lent: suspend () -> Any? = { pooled.http.get(url) { body.readEach { skip() }.let { } } }
        val call = if (byBlock) lent else whole
        val content =
            CompressedAnswerSuite.gzip(
                buildString {
                    while (length <
                        size
                    ) {
                        append("line ").append(length * 7919L % 10_007).append('\n')
                    }
                }.take(size),
            )
        val head = "HTTP/1.1 200 OK\r\ncontent-encoding: gzip\r\ncontent-length: ${content.size}\r\n\r\n".encodeToByteArray()
        val response = BufferFactory.managed().wrap(head + content)
        val end = response.limit()
        call.startCoroutine(completion)
        val link: MachineHarness = pooled.link(ClientRig.PLAIN)
        link.lending = Lending.Unchecked
        link.feed(response)
        val bytes =
            perCall(call) {
                response.position(0)
                response.setLimit(end)
                link.feed(response)
                link.discardOutput()
            } - bare()
        runBlocking { pooled.cut() }.let { }
        report("GET, HTTP/1.1, $size bytes that came as ${content.size} of gzip, ${if (byBlock) "by a block" else "whole"}", bytes)
        return bytes
    }

    /** What a compressed answer costs beyond a plain one is per answer and per buffer of 4 KiB, never per unpacked byte. */
    @Test
    fun aCompressedAnswer() {
        val small = packed(1024, byBlock = false)
        val large = packed(1 shl 16, byBlock = false)
        val smallLent = packed(1024, byBlock = true)
        val largeLent = packed(1 shl 16, byBlock = true)
        assertTrue(small <= PACKED, "$small B")
        assertTrue(large - small <= PACKED_64K, "$small B, then $large B")
        assertTrue(smallLent <= PACKED_BLOCK, "$smallLent B")
        assertTrue(largeLent - smallLent <= PACKED_64K, "$smallLent B, then $largeLent B")
    }

    private companion object {
        /**
         * As [HTTP11], and with C2 off 280 B more: the head copied without the two fields that describe the packed bytes, and the decompressor's
         * two callbacks. Its state, its chunks and the joined content are the client's spares and its pool's.
         */
        const val PACKED = 496L

        /** As [HTTP11_BLOCK_C1], and as above. */
        const val PACKED_BLOCK = 960L

        /** 64 KiB instead of one: a view of the piece for each step after the first. */
        const val PACKED_64K = 64L

        /** Looks at nothing, and is not [Bodies.Discard], for which nothing is unpacked. */
        val Unpacked = BodyDecoder { _, _ -> }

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
