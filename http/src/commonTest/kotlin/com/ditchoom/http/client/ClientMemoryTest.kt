@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.writeText
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.testkit.MachineHarness
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What a client takes from the memory it was given, it gives back: nothing is held once it has ended, whatever its calls did. */
class ClientMemoryTest {
    private val url = "$PLAIN/x"

    /**
     * What is still held after [calls] on a client that then ended: buffers not freed, or, on a pool, runs that did not come back. A view of
     * a pooled buffer holds its run until it is freed itself, which only the pool shows.
     */
    private suspend fun TestScope.heldAfter(calls: suspend TestScope.(ClientRig) -> Unit): Int {
        val counted = CountedMemory()
        ends(counted, calls)
        assertTrue(counted.made > 0)
        val pool = BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 1_024, defaultBufferSize = 8.KiB, factory = BufferFactory.Default)
        ends(pool, calls)
        val runs = pool.stats()
        pool.trim(ByteCount.ZERO)
        return counted.held + (runs.poolMisses - runs.currentPoolSize).toInt()
    }

    private suspend fun TestScope.ends(
        memory: BufferFactory,
        calls: suspend TestScope.(ClientRig) -> Unit,
    ) {
        val rig = ClientRig(memory = memory)
        calls(rig)
        rig.cut()
        runCurrent()
    }

    private suspend fun TestScope.answered(
        rig: ClientRig,
        answer: String,
        call: suspend HttpClient.() -> HttpResult<*>,
    ): MachineHarness {
        val result = async { rig.http.call() }
        runCurrent()
        val link = rig.link(PLAIN)
        link.feed(answer)
        runCurrent()
        result.await().let { }
        return link
    }

    private val small = "HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok"
    private val big = "HTTP/1.1 200 OK\r\ncontent-length: 20000\r\n\r\nfirst"

    @Test
    fun aCallAnsweredWhole() = runTest { assertEquals(0, heldAfter { rig -> answered(rig, small) { get(url, Bodies.Text) }.let { } }) }

    @Test
    fun aContentInManyPieces() =
        runTest {
            val held =
                heldAfter { rig ->
                    val call = async { rig.http.get(url, Bodies.Text) }
                    runCurrent()
                    val link = rig.link(PLAIN)
                    link.feed("HTTP/1.1 200 OK\r\ncontent-length: 4\r\n\r\nab")
                    link.feed("cd")
                    runCurrent()
                    assertEquals("abcd", call.await().success())
                }
            assertEquals(0, held)
        }

    @Test
    fun aRefusalAndAContentSent() =
        runTest {
            val held =
                heldAfter { rig ->
                    val no = "HTTP/1.1 400 Bad Request\r\nx-why: size\r\ncontent-length: 2\r\n\r\nno"
                    answered(rig, no) { post(url, HttpContent.of(Bodies.PlainText, "one"), Bodies.Text) }.let { }
                }
            assertEquals(0, held)
        }

    @Test
    fun aBlockThatLeavesItsAnswer() =
        runTest { assertEquals(0, heldAfter { rig -> answered(rig, big) { get(url) { head.status.code } }.let { } }) }

    @Test
    fun aRedirectAndABlockThatLeavesItsAnswer() =
        runTest {
            val held =
                heldAfter { rig ->
                    val call = async { rig.http.get(url) { head.status.code } }
                    runCurrent()
                    val link = rig.link(PLAIN)
                    link.feed("HTTP/1.1 302 Found\r\nlocation: /y\r\ncontent-length: 0\r\n\r\n")
                    runCurrent()
                    link.feed(big)
                    runCurrent()
                    call.await().success()
                }
            assertEquals(0, held)
        }

    @Test
    fun aCallCancelledBeforeItsAnswerAndOneCancelledInIt() =
        runTest {
            for (answer in listOf("", big)) {
                val held =
                    heldAfter { rig ->
                        val call = async { rig.http.get(url, Bodies.Text) }
                        runCurrent()
                        val link = rig.link(PLAIN)
                        if (answer.isNotEmpty()) link.feed(answer)
                        runCurrent()
                        call.cancel()
                        runCurrent()
                    }
                assertEquals(0, held, answer)
            }
        }

    @Test
    fun theSameOverHttp2() =
        runTest {
            val held =
                heldAfter { rig ->
                    val whole = async { rig.http.get("$A/x", Bodies.Text) }
                    val left = async { rig.http.get("$A/x") { head.status.code } }
                    val cancelled = async { rig.http.get("$A/x", Bodies.Text) }
                    runCurrent()
                    val peer = peer(rig, A)
                    peer.head(1, 200)
                    peer.data(1, "ok", end = true)
                    peer.head(3, 200)
                    peer.data(3, "first")
                    runCurrent()
                    assertEquals("ok", whole.await().success())
                    assertEquals(200, left.await().success())
                    cancelled.cancel()
                    runCurrent()
                }
            assertEquals(0, held)
        }

    /** The connection is made with its tables before its dial, and no link ever reaches them. */
    @Test
    fun anHttp2DialThatIsRefused() =
        runTest {
            val held =
                heldAfter { rig ->
                    val call = async { rig.http.get("$A/x", Bodies.Text) }
                    runCurrent()
                    rig.net(A).refuse(End.PeerReset(EndCode.None))
                    assertIs<HttpResult.NotSent>(call.await())
                }
            assertEquals(0, held)
        }

    @Test
    fun aBufferOfTheApplicationsOwnPoolThatWasSentGoesBackToIt() =
        runTest {
            val pool =
                BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 8, defaultBufferSize = 64.bytes, factory = BufferFactory.Default)
            for (cancelled in listOf(false, true)) {
                val rig = ClientRig()
                val mine = pool.allocate(3.bytes)
                mine.writeText("one")
                mine.resetForRead()
                val call = async { rig.http.post(url, HttpContent.of(Bodies.OctetStream, mine), Bodies.Discard) }
                runCurrent()
                val link = rig.link(PLAIN)
                if (cancelled) call.cancel() else link.feed(small)
                runCurrent()
                if (!cancelled) call.await().success()
                mine.freeNativeMemory()
                rig.cut()
                runCurrent()
                val runs = pool.stats()
                assertEquals(0L, runs.poolMisses - runs.currentPoolSize, "cancelled=$cancelled")
            }
            pool.trim(ByteCount.ZERO)
        }

    @Test
    fun aContentWrittenBesideTheCall() =
        runTest {
            val held =
                heldAfter { rig ->
                    val content =
                        HttpContent.streamed("text/plain", TransferTotal.Known(8.bytes)) {
                            write { writeText("half") }.let { }
                            write { writeText("rest") }.let { }
                        }
                    answered(rig, small) { put(url, content, Bodies.Text) }.let { }
                }
            assertEquals(0, held)
        }

    @Test
    fun aRedirectReadWhole() =
        runTest {
            val held =
                heldAfter { rig ->
                    val call =
                        async {
                            rig.http.get(url) {
                                val text = StringBuilder()
                                body.readEach { text.append(readString()) }
                                text.toString()
                            }
                        }
                    runCurrent()
                    val link = rig.link(PLAIN)
                    link.feed("HTTP/1.1 302 Found\r\nlocation: /y\r\ncontent-length: 0\r\n\r\n")
                    runCurrent()
                    link.feed(small)
                    runCurrent()
                    assertEquals("ok", call.await().success())
                }
            assertEquals(0, held)
        }

    @Test
    fun aBlockThatWaitsForItsContent() =
        runTest {
            for (redirected in listOf(false, true)) {
                val held =
                    heldAfter { rig ->
                        val call =
                            async {
                                rig.http.get(url) {
                                    val text = StringBuilder()
                                    body.readEach { text.append(readString()) }
                                    text.toString()
                                }
                            }
                        runCurrent()
                        val link = rig.link(PLAIN)
                        if (redirected) {
                            link.feed("HTTP/1.1 302 Found\r\nlocation: /y\r\ncontent-length: 2\r\n\r\nno")
                            runCurrent()
                        }
                        link.feed("HTTP/1.1 200 OK\r\ncontent-length: 4\r\n\r\n")
                        runCurrent()
                        link.feed("ab")
                        runCurrent()
                        link.feed("cd")
                        runCurrent()
                        assertEquals("abcd", call.await().success())
                    }
                assertEquals(0, held, "redirected=$redirected")
            }
        }

    @OptIn(com.ditchoom.sansio.RecordsRealBytes::class)
    @Test
    fun aClientThatKeepsItsInput() =
        runTest {
            val memory = CountedMemory()
            val recorder = Recorder(4.MiB, WhenFull.Stop)
            val rig = ClientRig(memory = memory) { it.withReplay(recorder, SentBytes.Keep) }
            answered(rig, small) { post(url, HttpContent.of(Bodies.PlainText, "one"), Bodies.Text) }.let { }
            rig.cut()
            runCurrent()
            recorder.release()
            assertEquals(0, memory.held)
        }

    @Test
    fun callsThatWereLeftDoNotUseUpTheReuse() =
        runTest {
            val rig = ClientRig()
            repeat(70) {
                val call = async { rig.http.get(url, Bodies.Text) }
                runCurrent()
                rig.link(PLAIN).let { }
                call.cancel()
                runCurrent()
            }
            assertEquals(0, rig.http.core.exchanges.size)
            answered(rig, small) { get(url, Bodies.Text) }.let { }
            assertEquals(1, rig.http.core.exchanges.size)
            rig.cut()
        }
}

/** Counts the buffers made and not freed. */
private class CountedMemory(
    private val inner: BufferFactory = BufferFactory.managed(),
) : BufferFactory by inner {
    var held = 0
        private set
    var made = 0
        private set

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer = Counted(inner.allocate(size, byteOrder)).also { held++ }.also { made++ }

    private inner class Counted(
        private val buffer: PlatformBuffer,
    ) : PlatformBuffer by buffer,
        BufferWrapper {
        private var freed = false

        override fun wrapped(): PlatformBuffer = buffer

        override fun freeNativeMemory() {
            if (!freed) held--
            freed = true
            buffer.freeNativeMemory()
        }
    }
}
