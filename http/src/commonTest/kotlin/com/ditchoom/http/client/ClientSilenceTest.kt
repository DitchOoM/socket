@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Silent
import com.ditchoom.http.SilentWait
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.io.Deadline
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The server of one call, whatever the version: the contract of the silence limit is the same on HTTP/1.1 and HTTP/2. */
internal interface SilenceServer {
    /** The client's call reached the server (its request was read). */
    fun interim()

    fun head(
        body: Int,
        end: Boolean = false,
    )

    fun piece(
        text: String,
        end: Boolean = false,
    )

    /** Whether the client ended the connection (HTTP/1.1) or this stream, and left the connection usable (HTTP/2). */
    fun endedByClient(): Boolean

    /** Whether the same client can carry another call on the connection that carried this one. */
    fun connectionStaysUsable(): Boolean
}

/** One contract: every row runs for every version. */
internal abstract class SilenceContract {
    abstract fun rig(
        pause: (Int) -> Unit = Pool.NoPause,
        settings: (HttpSettings) -> HttpSettings = { it },
    ): ClientRig

    abstract fun url(): String

    /** The server for the call just started on [rig]. */
    abstract fun TestScope.server(
        rig: ClientRig,
        stalled: Boolean = false,
    ): SilenceServer

    private fun TestScope.call(
        rig: ClientRig,
        request: HttpRequest = HttpRequest.of(com.ditchoom.http.Method.Get, url()),
    ): Deferred<HttpResult<Unit>> =
        async {
            rig.http.send(request) {
                body.readEach { }
                Unit
            }
        }

    private fun TestScope.pass(
        rig: ClientRig,
        time: Duration,
    ) {
        rig.clock.advance(time.inWholeNanoseconds)
        runCurrent()
    }

    @Test
    fun silentBeforeTheHeadEndsTheCall() =
        runTest {
            val rig = rig()
            val call = call(rig)
            runCurrent()
            val server = server(rig)
            pass(rig, 9.seconds)
            assertFalse(call.isCompleted, "9 s is within 10 s")
            pass(rig, 2.seconds)
            val result = call.await()
            val failed = assertIs<HttpResult.NoResponse>(result, "$result")
            val silent = assertIs<Silent>(failed.why)
            assertEquals(SilentWait.Head, silent.wait)
            assertEquals(10.seconds, silent.limit)
            assertTrue(server.endedByClient())
            rig.cut()
        }

    @Test
    fun aHeadWithin10SecondsDoesNotEndIt() =
        runTest {
            val rig = rig()
            val call = call(rig)
            runCurrent()
            val server = server(rig)
            pass(rig, 9.seconds)
            server.head(body = 2)
            server.piece("ok", end = true)
            runCurrent()
            pass(rig, 1.minutes)
            assertIs<HttpResult.Success<*>>(call.await())
            rig.cut()
        }

    @Test
    fun anInterimAnswerIsProgress() =
        runTest {
            val rig = rig()
            val call = call(rig)
            runCurrent()
            val server = server(rig)
            repeat(5) {
                pass(rig, 9.seconds)
                server.interim()
                runCurrent()
            }
            assertFalse(call.isCompleted, "50 s of interim answers every 9 s")
            server.head(body = 0, end = true)
            runCurrent()
            assertIs<HttpResult.Success<*>>(call.await())
            rig.cut()
        }

    @Test
    fun silentInTheMiddleOfTheBodyCutsItWithATypedEnd() =
        runTest {
            val rig = rig()
            val call = call(rig)
            runCurrent()
            val server = server(rig)
            server.head(body = 100)
            server.piece("first")
            runCurrent()
            pass(rig, 11.seconds)
            val result = call.await()
            val incomplete = assertIs<HttpResult.Incomplete>(result, "$result")
            val why = assertIs<End.Lost>(incomplete.why)
            assertEquals(LossKind.CallSilent, why.why)
            assertTrue(server.endedByClient())
            rig.cut()
        }

    @Test
    fun aSlowBodyWithAByteEvery9SecondsForTenMinutesFinishes() =
        runTest {
            val rig = rig()
            val call = call(rig)
            runCurrent()
            val server = server(rig)
            val pieces = 66
            server.head(body = pieces)
            repeat(pieces - 1) {
                pass(rig, 9.seconds)
                server.piece("x")
                runCurrent()
            }
            pass(rig, 9.seconds)
            server.piece("x", end = true)
            runCurrent()
            assertIs<HttpResult.Success<*>>(call.await())
            rig.cut()
        }

    @Test
    fun switchedOffNothingEnds() =
        runTest {
            val rig = rig(settings = { it.withSilence(Silence.Off) })
            val call = call(rig)
            runCurrent()
            val server = server(rig)
            pass(rig, 30.minutes)
            assertFalse(call.isCompleted)
            server.head(body = 0, end = true)
            runCurrent()
            assertIs<HttpResult.Success<*>>(call.await())
            rig.cut()
        }

    @Test
    fun aCallsOwnSilenceWinsOverTheClients() =
        runTest {
            val rig = rig()
            val call = call(rig, HttpRequest.of(com.ditchoom.http.Method.Get, url()).withSilence(Silence.After.of(2.seconds)))
            runCurrent()
            server(rig)
            pass(rig, 3.seconds)
            val silent = assertIs<Silent>(assertIs<HttpResult.NoResponse>(call.await()).why)
            assertEquals(2.seconds, silent.limit)
            rig.cut()
        }

    @Test
    fun aCallSwitchedOffAloneWaitsWhateverTheClientSays() =
        runTest {
            val rig = rig()
            val call = call(rig, HttpRequest.of(com.ditchoom.http.Method.Get, url()).withSilence(Silence.Off))
            runCurrent()
            val server = server(rig)
            pass(rig, 5.minutes)
            assertFalse(call.isCompleted)
            server.head(body = 0, end = true)
            runCurrent()
            assertIs<HttpResult.Success<*>>(call.await())
            rig.cut()
        }

    private fun upload(
        size: Int,
        gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null,
    ): HttpRequest =
        HttpRequest.of(com.ditchoom.http.Method.Post, url()).withContent(
            HttpContent.streamed(
                "text/plain",
                com.ditchoom.sansio.TransferTotal
                    .Known(size.bytes),
            ) {
                if (gate == null) {
                    write { writeText("x".repeat(size)) }.let { }
                } else {
                    write { writeText("x".repeat(10)) }.let { }
                    gate.await()
                    write { writeText("x".repeat(size - 10)) }.let { }
                }
            },
        )

    @Test
    fun anUploadTheServerStopsTakingEndsTheCall() =
        runTest {
            val rig = rig()
            val call = call(rig, upload(50_000))
            runCurrent()
            val server = server(rig, stalled = true)
            runCurrent()
            pass(rig, 9.seconds)
            assertFalse(call.isCompleted)
            pass(rig, 2.seconds)
            assertTrue(call.isCompleted, "the upload went on")
            val silent = assertIs<Silent>(assertIs<HttpResult.NoResponse>(call.await()).why)
            assertEquals(SilentWait.Upload, silent.wait)
            assertTrue(server.endedByClient())
            rig.cut()
        }

    @Test
    fun anAppThatPausesItsOwnUploadForAMinuteIsNotSilentAndNoWaitRunsUntilTheLastByteIsOut() =
        runTest {
            val rig = rig()
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val call = call(rig, upload(100, gate))
            runCurrent()
            val server = server(rig)
            runCurrent()
            pass(rig, 1.minutes)
            assertFalse(call.isCompleted, "the app has not given its next piece: not even the head is waited for")
            gate.complete(Unit)
            runCurrent()
            pass(rig, 9.seconds)
            assertFalse(call.isCompleted, "the head is waited for from the last byte out")
            server.head(body = 0, end = true)
            runCurrent()
            assertIs<HttpResult.Success<*>>(call.await())
            rig.cut()
        }

    @Test
    fun aHeadAtTheInstantOfTheLimitWinsWhenItCameBeforeTheCut() =
        runTest {
            var serverAtLimit: (() -> Unit)? = null
            val rig = rig(pause = { if (it == Pool.BEFORE_SILENCE_CUT) serverAtLimit?.invoke() })
            val call = call(rig)
            runCurrent()
            val server = server(rig)
            serverAtLimit = {
                serverAtLimit = null
                server.head(body = 0, end = true)
            }
            pass(rig, 10.seconds)
            runCurrent()
            assertIs<HttpResult.Success<*>>(call.await(), "the last byte and the limit came together: one winner, and it is the byte")
            rig.cut()
        }

    @Test
    fun aLookThatEndsAnAttemptTooLateDoesNotEndTheCallAfterIt() =
        runTest {
            var beforeTheEnd: (() -> Unit)? = null
            val rig = rig(pause = { if (it == Pool.AT_SILENCE_VERDICT) beforeTheEnd?.invoke() })
            val results = ArrayList<HttpResult<Unit>>()
            var begun = 0
            val calls =
                launch(Dispatchers.Unconfined) {
                    repeat(2) {
                        begun++
                        results += rig.http.send(HttpRequest.of(com.ditchoom.http.Method.Get, url())) { body.readEach { }.let { } }
                    }
                }
            runCurrent()
            val server = server(rig)
            var begunInTheLook = 0
            beforeTheEnd = {
                beforeTheEnd = null
                server.head(body = 0, end = true)
                begunInTheLook = begun
            }
            pass(rig, 10.seconds)
            assertEquals(2, begunInTheLook, "the answer came inside the look, and the caller went on to its next call there")
            assertIs<HttpResult.Success<*>>(results.first())
            pass(rig, 9.seconds)
            assertEquals(1, results.size, "the second call has a limit of its own")
            pass(rig, 1.seconds)
            assertIs<Silent>(assertIs<HttpResult.NoResponse>(results.last()).why)
            calls.join()
            rig.cut()
        }

    @Test
    fun aPieceThatCameWhileItsReaderCouldNotRunIsNoSilence() =
        runTest {
            val rig = rig()
            val call = call(rig)
            runCurrent()
            val server = server(rig)
            server.head(body = 10)
            runCurrent()
            pass(rig, 5.seconds)
            // The reader was woken, and its thread has something else to do for longer than the limit.
            server.piece("first")
            rig.clock.advance(11.seconds.inWholeNanoseconds)
            assertFalse(server.endedByClient(), "what was asked for is there: nobody waits for the server")
            runCurrent()
            pass(rig, 9.seconds)
            assertFalse(call.isCompleted, "the reader waits again, for 9 s")
            pass(rig, 1.seconds)
            val why = assertIs<End.Lost>(assertIs<HttpResult.Incomplete>(call.await()).why)
            assertEquals(LossKind.CallSilent, why.why)
            rig.cut()
        }

    @Test
    fun aBlockThatReadsBetweenTheLookAndTheSwapStillHasItsSilenceWatched() =
        runTest {
            var readsNow: (() -> Unit)? = null
            val rig = rig(pause = { if (it == Pool.AT_SILENCE_READING) readsNow?.invoke() })
            val gate = CompletableDeferred<Unit>()
            val call =
                async {
                    rig.http.send(HttpRequest.of(com.ditchoom.http.Method.Get, url())) {
                        // What came is held unread until the limit looks at it; then the block reads it all at once, inside that look.
                        readsNow = {
                            readsNow = null
                            this@runTest.launch(start = CoroutineStart.UNDISPATCHED) { body.readEach { } }
                        }
                        gate.await()
                        Unit
                    }
                }
            runCurrent()
            val server = server(rig)
            server.head(body = 100)
            server.piece("first")
            runCurrent()
            pass(rig, 11.seconds)
            // The block read what was held, so the server is waited for again, and it says nothing.
            pass(rig, 11.seconds)
            assertTrue(server.endedByClient(), "a server that went silent after the block read is noticed")
            gate.complete(Unit)
            runCurrent()
            call.await()
            rig.cut()
        }

    /** A call whose block reads one piece and is then away from its reads until [back]. */
    private fun TestScope.awayAfterAPiece(
        rig: ClientRig,
        back: CompletableDeferred<Unit>,
        pieces: Int,
    ): Deferred<HttpResult<Int>> =
        async {
            rig.http.send(HttpRequest.of(com.ditchoom.http.Method.Get, url())) {
                var got = 0
                body.readEach {
                    got += remaining
                    skip()
                    if (got == pieces) back.await()
                }
                got
            }
        }

    @Test
    fun aBodyTheAppDoesNotReadIsNotCutByALookMadeForAnotherCall() =
        runTest {
            val rig = rig()
            val back = CompletableDeferred<Unit>()
            val held =
                async {
                    rig.http.send(HttpRequest.of(com.ditchoom.http.Method.Get, url())) {
                        back.await()
                        body.readEach { }
                        Unit
                    }
                }
            runCurrent()
            val server = server(rig)
            server.head(body = 10)
            server.piece("first")
            runCurrent()
            pass(rig, 11.seconds)
            // Another call of the same client: its limit is looked at for all calls, the one the app holds too.
            val other = call(rig)
            runCurrent()
            pass(rig, 11.seconds)
            assertFalse(held.isCompleted, "the app does not read it: that is no silence of the server")
            back.complete(Unit)
            runCurrent()
            server.piece("later", end = true)
            runCurrent()
            assertIs<HttpResult.Success<*>>(held.await())
            other.cancel()
            runCurrent()
            rig.cut()
        }

    @Test
    fun aBlockThatWorksOnItsLastPiecePastTheLimitIsNotCut() =
        runTest {
            val rig = rig()
            val back = CompletableDeferred<Unit>()
            val call = awayAfterAPiece(rig, back, pieces = 5)
            runCurrent()
            val server = server(rig)
            server.head(body = 10)
            server.piece("first")
            runCurrent()
            repeat(3) { pass(rig, 11.seconds) }
            assertFalse(server.endedByClient(), "the app has not asked for more")
            back.complete(Unit)
            runCurrent()
            pass(rig, 9.seconds)
            assertFalse(call.isCompleted, "the server is waited for from the read on")
            server.piece("later", end = true)
            runCurrent()
            assertEquals(10, call.await().success())
            rig.cut()
        }

    @Test
    fun aServerThatIsSilentOnceTheBlockIsBackAtItsReadsIsCutALimitLater() =
        runTest {
            val rig = rig()
            val back = CompletableDeferred<Unit>()
            val call = awayAfterAPiece(rig, back, pieces = 5)
            runCurrent()
            val server = server(rig)
            server.head(body = 10)
            server.piece("first")
            runCurrent()
            pass(rig, 1.minutes)
            back.complete(Unit)
            runCurrent()
            pass(rig, 9.seconds)
            assertFalse(call.isCompleted)
            pass(rig, 1.seconds)
            val why = assertIs<End.Lost>(assertIs<HttpResult.Incomplete>(call.await()).why)
            assertEquals(LossKind.CallSilent, why.why)
            rig.cut()
        }

    @Test
    fun aBlockThatHasNotBegunToReadIsNotCut() =
        runTest {
            val rig = rig()
            val back = CompletableDeferred<Unit>()
            val call =
                async {
                    rig.http.send(HttpRequest.of(com.ditchoom.http.Method.Get, url())) {
                        back.await()
                        body.readEach { }
                        Unit
                    }
                }
            runCurrent()
            val server = server(rig)
            server.head(body = 5)
            runCurrent()
            repeat(3) { pass(rig, 11.seconds) }
            assertFalse(server.endedByClient(), "the app has not asked for the content yet")
            back.complete(Unit)
            server.piece("first", end = true)
            runCurrent()
            assertIs<HttpResult.Success<*>>(call.await())
            rig.cut()
        }

    /** A block whose reads each [wait] for [bound] at most and which is [away] between two of them. */
    private suspend fun TestScope.cutAfterLooks(
        bound: Duration,
        away: Duration,
        looks: Int,
        wait: suspend ReceiveStream.() -> Unit = { read(Deadline.Within(bound)) { skip() }.let { } },
    ): List<Boolean> {
        val rig = rig()
        val again = ArrayDeque(List(looks) { CompletableDeferred<Unit>() })
        val steps = again.toList()
        val call =
            async {
                rig.http.send(HttpRequest.of(com.ditchoom.http.Method.Get, url())) {
                    for (step in steps) {
                        body.wait()
                        step.await()
                    }
                }
            }
        runCurrent()
        val server = server(rig)
        server.head(body = 10)
        runCurrent()
        val ended = ArrayList<Boolean>()
        for (step in steps) {
            testScheduler.advanceTimeBy(bound)
            pass(rig, bound)
            ended += server.endedByClient()
            pass(rig, away)
            step.complete(Unit)
            runCurrent()
        }
        call.await().let { }
        rig.cut()
        return ended
    }

    @Test
    fun readsWithADeadlineAddUpToTheLimit() =
        runTest {
            assertEquals(listOf(false, false, true), cutAfterLooks(4.seconds, Duration.ZERO, 3), "12 s of waiting in three reads")
        }

    @Test
    fun theTimeBetweenReadsWithADeadlineDoesNotCount() =
        runTest {
            assertEquals(listOf(false, false, true), cutAfterLooks(4.seconds, 1.minutes, 3), "8 s of waiting in two minutes, then 12 s")
        }

    @Test
    fun theTimeAfterAReadThatWasCancelledDoesNotCount() =
        runTest {
            val cut =
                cutAfterLooks(4.seconds, 1.minutes, 3) {
                    withTimeoutOrNull(4.seconds) { read(Deadline.UntilClosed) { skip() } }.let { }
                }
            assertEquals(listOf(false, false, true), cut, "8 s of waiting in two minutes, then 12 s")
        }

    @Test
    fun theLimitFirstThenALateHeadIsRefusedAndTheCallIsSilent() =
        runTest {
            val rig = rig()
            val call = call(rig)
            runCurrent()
            val server = server(rig)
            pass(rig, 10.seconds)
            runCurrent()
            assertIs<Silent>(assertIs<HttpResult.NoResponse>(call.await()).why)
            if (server.connectionStaysUsable()) runCatching { server.head(body = 0, end = true) }
            runCurrent()
            rig.cut()
        }

    @Test
    fun theLimitIsSetAndChecked() {
        assertEquals(Silence.After.of(10.seconds), HttpSettings.Default.silence)
        assertEquals(Silence.Off, HttpSettings.Default.withSilence(Silence.Off).silence)
        for (bad in listOf(Duration.ZERO, (-1).seconds, Duration.INFINITE)) {
            try {
                Silence.After.of(bad)
                throw AssertionError("$bad was accepted")
            } catch (_: HttpSettingOutOfRange) {
            }
        }
    }
}

internal class Http11SilenceTest : SilenceContract() {
    override fun rig(
        pause: (Int) -> Unit,
        settings: (HttpSettings) -> HttpSettings,
    ) = ClientRig(pause = pause, settings = settings)

    override fun url(): String = "$PLAIN/x"

    override fun TestScope.server(
        rig: ClientRig,
        stalled: Boolean,
    ): SilenceServer {
        val link = if (stalled) rig.link(PLAIN, room = 100) else rig.link(PLAIN)
        runCurrent()
        return object : SilenceServer {
            override fun interim() = link.feed("HTTP/1.1 102 Processing\r\n\r\n")

            override fun head(
                body: Int,
                end: Boolean,
            ) = link.feed("HTTP/1.1 200 OK\r\nContent-Length: $body\r\n\r\n")

            override fun piece(
                text: String,
                end: Boolean,
            ) = link.feed(text)

            override fun endedByClient(): Boolean = link.isEnded

            override fun connectionStaysUsable(): Boolean = !link.isEnded
        }
    }
}

internal class Http2SilenceTest : SilenceContract() {
    override fun rig(
        pause: (Int) -> Unit,
        settings: (HttpSettings) -> HttpSettings,
    ) = ClientRig(pause = pause, settings = settings)

    override fun url(): String = "$A/x"

    override fun TestScope.server(
        rig: ClientRig,
        stalled: Boolean,
    ): SilenceServer {
        val peer: Http2Peer = if (stalled) peer(rig, A, 4 to 1000L) else peer(rig, A)
        return object : SilenceServer {
            override fun interim() = peer.interim(1, 102)

            override fun head(
                body: Int,
                end: Boolean,
            ) = peer.head(1, 200, "content-length" to "$body", end = end)

            override fun piece(
                text: String,
                end: Boolean,
            ) = peer.data(1, text, end)

            override fun endedByClient(): Boolean = peer.frames().any { it.type == RST_STREAM }

            override fun connectionStaysUsable(): Boolean = peer.frames().none { it.type == GOAWAY }
        }
    }

    private companion object {
        const val RST_STREAM = 0x3
        const val GOAWAY = 0x7
    }
}
