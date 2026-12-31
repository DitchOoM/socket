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
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.writeText
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.io.Deadline
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.testkit.MachineHarness
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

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

    /** The test's own thread, as a main thread: what a call encodes goes to a worker and comes back. */
    private class AMainThread(
        private val on: CoroutineDispatcher,
    ) : MainCoroutineDispatcher() {
        override val immediate: MainCoroutineDispatcher get() = this

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = on.dispatch(context, block)
    }

    @Test
    fun aCallFromAMainThreadCancelledAsItsContentWasEncoded() =
        runTest {
            val held =
                heldAfter { rig ->
                    lateinit var call: Job
                    val encoder =
                        object : BodyEncoder<String> by Bodies.PlainText {
                            override fun encode(
                                value: String,
                                buffers: BufferFactory,
                            ): ReadBuffer = Bodies.PlainText.encode(value, buffers).also { call.cancel() }
                        }
                    call =
                        launch(AMainThread(StandardTestDispatcher(testScheduler)), CoroutineStart.LAZY) {
                            rig.http.post(url, HttpContent.of(encoder, "one"), Bodies.Text).let { }
                        }
                    call.join()
                }
            assertEquals(0, held)
        }

    @Test
    fun aCallWhoseContentCannotBeEncoded() =
        runTest {
            class Unencodable : RuntimeException()
            val held =
                heldAfter { rig ->
                    val encoder =
                        object : BodyEncoder<String> by Bodies.PlainText {
                            override fun encode(
                                value: String,
                                buffers: BufferFactory,
                            ): ReadBuffer = throw Unencodable()
                        }
                    // The client's memory is used, so that there is something to hold.
                    answered(rig, small) { get(url, Bodies.Text) }.let { }
                    assertFailsWith<Unencodable> { rig.http.post(url, HttpContent.of(encoder, "one"), Bodies.Text) }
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

    /**
     * What a live client holds after each of three rounds of [round], and after its end. A call that left gives back what it held, so
     * every round ends where the first did, and the end leaves nothing.
     */
    private suspend fun TestScope.heldByRounds(
        settings: (HttpSettings) -> HttpSettings = { it },
        before: suspend TestScope.(ClientRig) -> Unit = {},
        round: suspend TestScope.(ClientRig) -> Unit,
    ): List<Int> {
        val counted = CountedMemory()
        val rig = ClientRig(memory = counted, settings = settings)
        before(rig)
        val held = ArrayList<Int>()
        repeat(3) {
            round(rig)
            runCurrent()
            held.add(counted.held)
        }
        rig.cut()
        runCurrent()
        held.add(counted.held)
        return held
    }

    private fun assertSteady(held: List<Int>) {
        assertEquals(List(3) { held[0] } + 0, held)
    }

    private suspend fun TestScope.cancelled(call: Deferred<*>) {
        runCurrent()
        call.cancel()
        runCurrent()
    }

    @Test
    fun aCallCancelledWhileItsHttp2ConnectionIsDialled() =
        runTest {
            assertSteady(heldByRounds { rig -> cancelled(async { rig.http.get("$A/x", Bodies.Text) }) })
        }

    /** The pool lent it a connection that is still dialing: the call has a place no link ever runs, and leaving it ends the dial. */
    @Test
    fun aCallCancelledWhileItsHttp11ConnectionIsDialled() =
        runTest {
            assertSteady(heldByRounds { rig -> cancelled(async { rig.http.get(url, Bodies.Text) }) })
        }

    @Test
    fun aCallCancelledWhileItWaitsForAConnectionOfAFullPool() =
        runTest {
            lateinit var first: Deferred<HttpResult<String>>
            lateinit var link: MachineHarness
            val held =
                heldByRounds(
                    settings = { it.withPool(PoolLimits.Default.withMaxConnections(1)) },
                    before = { rig ->
                        first = async { rig.http.get(url, Bodies.Text) }
                        runCurrent()
                        link = rig.link(PLAIN)
                        runCurrent()
                    },
                ) { rig -> cancelled(async { rig.http.get(url, Bodies.Text) }) }
            assertSteady(held)
            assertIs<HttpResult.NoResponse>(first.await())
            link.let { }
        }

    @Test
    fun aCallCancelledWhileItWaitsForAStreamOfAFullHttp2Connection() =
        runTest {
            lateinit var first: Deferred<HttpResult<String>>
            val held =
                heldByRounds(
                    before = { rig ->
                        first = async { rig.http.get("$A/x", Bodies.Text) }
                        runCurrent()
                        peer(rig, A, Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1L).let { }
                    },
                ) { rig -> cancelled(async { rig.http.get("$A/x", Bodies.Text) }) }
            assertSteady(held)
            first.await().let { }
        }

    @Test
    fun aCallWhoseWaitForADialOrAConnectionEndsBusy() =
        runTest {
            for (origin in listOf(A, PLAIN)) {
                lateinit var first: Deferred<HttpResult<String>>
                val held =
                    heldByRounds(
                        settings = { it.withPool(PoolLimits.Default.withMaxConnections(1).withWait(Deadline.Within(1.seconds))) },
                        before = { rig ->
                            first = async { rig.http.get("$origin/x", Bodies.Text) }
                            runCurrent()
                        },
                    ) { rig ->
                        val waits = async { rig.http.get("$origin/x", Bodies.Text) }
                        runCurrent()
                        pass(rig, 1.seconds)
                        assertIs<RequestNotSent.AllBusy>(assertIs<HttpResult.NotSent>(waits.await()).why)
                    }
                assertSteady(held)
                first.await().let { }
            }
        }

    /** Two calls wait for one dial; the first leaves, the second goes on and is answered on the connection the dial made. */
    @Test
    fun aCallCancelledWhileASecondSharesItsDialAndGoesOn() =
        runTest {
            val counted = CountedMemory()
            val rig = ClientRig(memory = counted)
            val leaves = async { rig.http.get("$A/x", Bodies.Text) }
            val stays = async { rig.http.get("$A/x", Bodies.Text) }
            cancelled(leaves)
            val peer = peer(rig, A)
            peer.head(1, 200)
            peer.data(1, "ok", end = true)
            runCurrent()
            assertEquals("ok", stays.await().success())
            rig.cut()
            runCurrent()
            assertEquals(0, counted.held)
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
internal class CountedMemory(
    private val inner: BufferFactory = BufferFactory.managed(),
) : BufferFactory by inner {
    var held = 0
        private set
    var made = 0
        private set

    /** The memory of the buffers [held]. */
    var heldBytes = 0L
        private set

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer = Counted(inner.allocate(size, byteOrder)).also { held++ }.also { made++ }.also { heldBytes += it.capacity }

    private inner class Counted(
        private val buffer: PlatformBuffer,
    ) : PlatformBuffer by buffer,
        BufferWrapper {
        private var freed = false

        override fun wrapped(): PlatformBuffer = buffer

        override fun freeNativeMemory() {
            if (!freed) {
                held--
                heldBytes -= buffer.capacity
            }
            freed = true
            buffer.freeNativeMemory()
        }
    }
}
