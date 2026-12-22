@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.TooManyInterimHeads
import com.ditchoom.http.Url
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.ClientRig.Companion.B
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.Unavailable
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** `NotSent` promises that the request may be sent again. Whatever came after an attempt a server may have acted on, the call is not that. */
class NotSentTest {
    private object TooSlow : Unavailable

    private object TcpRefused : Unavailable

    /** Gives up on the attempt when the test says, and answers a failure of its own. */
    private class GivesUp : Interceptor {
        val patience = Job()

        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> =
            try {
                withContext(patience) { attempt.run() }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                CallResult.failed(TooSlow)
            }
    }

    @Test
    fun aRequestAnInterceptorGaveUpOnAfterItWentOutMayHaveBeenActedOn() =
        runTest {
            val rig = ClientRig()
            val gives = GivesUp()
            val api = rig.http.at(PLAIN).intercept(gives)
            val call = async { api.post(RequestTarget("/orders"), HttpContent.of(Bodies.PlainText, "one"), Bodies.Discard) }
            runCurrent()
            val link = rig.link(PLAIN)
            runCurrent()
            assertTrue(link.requestLine().startsWith("POST /orders"), "the server has it")
            gives.patience.cancel()
            runCurrent()
            assertEquals(TooSlow, assertIs<HttpResult.NoResponse>(call.await()).why)
            rig.cut()
        }

    @Test
    fun aRequestSentAgainForWhichThereIsNoConnectionWasSentAllTheSame() =
        runTest {
            val rig = ClientRig()
            val url = Url("$A/x")
            val warm = async { rig.http.get(url, Bodies.Discard) }
            runCurrent()
            val peer = peer(rig, A)
            peer.head(1, 200, end = true)
            runCurrent()
            warm.await().success()
            rig.servers[A] = Server.Refuses(TcpRefused)
            val call = async { rig.http.get(url, Bodies.Discard) }
            runCurrent()
            rig.net(A).link.lose()
            runCurrent()
            assertEquals(TcpRefused, assertIs<HttpResult.NoResponse>(call.await()).why)
            rig.cut()
        }

    @Test
    fun aCallWhoseRedirectWasNotProcessedWasActedOnByTheServerThatSentIt() =
        runTest {
            val rig = ClientRig()
            val call = async { rig.http.post(Url("$A/x"), HttpContent.None, Bodies.Discard) }
            runCurrent()
            val first = peer(rig, A)
            first.head(1, 307, "location" to "$B/y", end = true)
            runCurrent()
            val second = peer(rig, B)
            second.rst(1, Http2Peer.REFUSED_STREAM)
            runCurrent()
            second.rst(3, Http2Peer.REFUSED_STREAM)
            runCurrent()
            assertIs<NotProcessed>(assertIs<HttpResult.NoResponse>(call.await()).why)
            rig.cut()
        }

    /** Takes the first answer's head for reason enough to ask again. */
    private class AsksTwice : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            attempt.run().let { }
            return attempt.run()
        }
    }

    @Test
    fun aBlockReadsOnlyTheResponseOfTheLastRunAndTheOneBeforeGivesItsConnectionBack() =
        runTest {
            val rig = ClientRig()
            val api = rig.http.at(PLAIN).intercept(AsksTwice())
            val read = StringBuilder()
            val call =
                async {
                    api.get(RequestTarget("/x")) {
                        body.readEach { read.append(readString()) }
                        head.status.code
                    }
                }
            runCurrent()
            val first = rig.link(PLAIN)
            first.feed("HTTP/1.1 200 OK\r\ncontent-length: 20000\r\n\r\nfirst")
            runCurrent()
            assertTrue(first.isEnded)
            assertEquals(0, first.keptOutstanding)
            val second = rig.link(PLAIN)
            second.feed("HTTP/1.1 201 Created\r\ncontent-length: 6\r\n\r\nsecond")
            runCurrent()
            assertEquals(201, call.await().success())
            assertEquals("second", read.toString())
            rig.cut()
        }

    /** Answers a failure though the attempt had one of its own. */
    private class Overrules : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            attempt.run().let { }
            return CallResult.failed(TooSlow)
        }
    }

    @Test
    fun aResponseAnInterceptorOverrulesIsGivenUpAndTheBlockNeverRuns() =
        runTest {
            val rig = ClientRig()
            val api = rig.http.at(PLAIN).intercept(Overrules())
            var ran = 0
            val call = async { api.get(RequestTarget("/x")) { ran++ } }
            runCurrent()
            val link = rig.link(PLAIN)
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 20000\r\n\r\nfirst")
            runCurrent()
            assertEquals(TooSlow, assertIs<HttpResult.NoResponse>(call.await()).why)
            assertEquals(0, ran)
            assertTrue(link.isEnded)
            assertEquals(0, link.keptOutstanding)
            rig.cut()
        }

    @Test
    fun anotherRunOfACallThatWasRedirectedIsTheCallsOwnRequestAgain() =
        runTest {
            val rig = ClientRig()
            val api = rig.http.at(PLAIN).intercept(AsksTwice())
            val call = async { api.post(RequestTarget("/order"), HttpContent.of(Bodies.PlainText, "one"), Bodies.Text) }
            runCurrent()
            val link = rig.link(PLAIN)
            for (run in 1..2) {
                val sent = link.written()
                assertTrue(sent.startsWith("POST /order "), "run $run: $sent")
                assertTrue(sent.endsWith("one"), "run $run: $sent")
                link.feed("HTTP/1.1 303 See Other\r\nlocation: /done\r\ncontent-length: 0\r\n\r\n")
                runCurrent()
                assertTrue(link.written().startsWith("GET /done "))
                link.feed("HTTP/1.1 200 OK\r\ncontent-length: 1\r\n\r\n$run")
                runCurrent()
            }
            assertEquals("2", call.await().success())
            rig.cut()
        }

    @Test
    fun aWrittenContentIsNotSentByAnotherRunAndTheFirstAnswerStands() =
        runTest {
            val rig = ClientRig()
            val api = rig.http.at(PLAIN).intercept(AsksTwice())
            var written = 0
            val content =
                HttpContent.streamed("text/plain", TransferTotal.Known(3.bytes)) {
                    written++
                    write { writeText("one") }
                }
            val call = async { api.post(RequestTarget("/order"), content, Bodies.Text) }
            runCurrent()
            val link = rig.link(PLAIN)
            runCurrent()
            assertTrue(link.written().startsWith("POST /order "))
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 5\r\n\r\nfirst")
            runCurrent()
            assertEquals("first", call.await().success())
            assertEquals(1, written)
            assertEquals("", link.written(), "nothing was sent again")
            rig.cut()
        }

    @Test
    fun aServerThatOnlyEverSaysWaitIsNotWaitedForWithoutEnd() =
        runTest {
            val rig = ClientRig()
            val one = async { rig.http.get(Url("$PLAIN/x"), Bodies.Text) }
            runCurrent()
            val link = rig.link(PLAIN)
            repeat(100) { link.feed("HTTP/1.1 102 Processing\r\n\r\n") }
            runCurrent()
            assertTrue(one.isActive, "a hundred are a server at work")
            link.feed("HTTP/1.1 102 Processing\r\n\r\n")
            runCurrent()
            assertIs<TooManyInterimHeads>(assertIs<HttpResult.NoResponse>(one.await()).why)
            assertTrue(link.isEnded)

            val two = async { rig.http.get(Url("$A/x"), Bodies.Text) }
            runCurrent()
            val peer = peer(rig, A)
            repeat(101) { peer.interim(1, 102) }
            runCurrent()
            assertIs<TooManyInterimHeads>(assertIs<HttpResult.NoResponse>(two.await()).why)
            assertEquals(1, peer.wrote(Http2Peer.RST_STREAM).size, "the one stream goes, the connection stays")
            rig.cut()
        }

    /** What a call that leaves its answer half read still holds of the client's memory, with a redirect before it or without. */
    private suspend fun TestScope.heldAfterLeaving(redirected: Boolean): Int {
        val memory = CountedMemory()
        val rig = ClientRig(memory = memory)
        val call = async { rig.http.get(Url("$PLAIN/x")) { head.status.code } }
        runCurrent()
        val link = rig.link(PLAIN)
        if (redirected) {
            link.feed("HTTP/1.1 302 Found\r\nlocation: /y\r\ncontent-length: 0\r\n\r\n")
            runCurrent()
        }
        link.feed("HTTP/1.1 200 OK\r\ncontent-length: 20000\r\n\r\nfirst")
        runCurrent()
        call.await().success()
        rig.cut()
        runCurrent()
        return memory.held
    }

    @Test
    fun aRedirectedCallThatLeavesItsAnswerHoldsNoMoreThanAnyOther() =
        runTest { assertEquals(heldAfterLeaving(redirected = false), heldAfterLeaving(redirected = true)) }
}

/** Counts the buffers made and not freed. */
private class CountedMemory(
    private val inner: BufferFactory = BufferFactory.managed(),
) : BufferFactory by inner {
    var held = 0
        private set

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer = Counted(inner.allocate(size, byteOrder)).also { held++ }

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
