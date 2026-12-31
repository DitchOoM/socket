@file:OptIn(ExperimentalHttpApi::class, ExperimentalSansIoApi::class, ExperimentalIoApi::class, InternalHttpApi::class)

package com.ditchoom.http.client.whole

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.Silent
import com.ditchoom.http.SilentWait
import com.ditchoom.http.Status
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.CallConnection
import com.ditchoom.http.client.CallProgress
import com.ditchoom.http.client.CallState
import com.ditchoom.http.client.CallTracking
import com.ditchoom.http.client.ConnectLimit
import com.ditchoom.http.client.HttpBusy
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.Silence
import com.ditchoom.http.client.send
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Wait
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.TransferCallback
import com.ditchoom.sansio.TransferState
import com.ditchoom.sansio.TransferTotal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The server of one client in virtual time, which lets one request run at a time: the version's own reason why a second one waits. */
interface OneAtATime {
    val http: HttpClient
    val url: String
    val version: HttpVersion

    /** Everything that can go on does, after [time] has passed. */
    fun pass(time: Duration = Duration.ZERO)

    /** The dial under way comes up. */
    fun comesUp()

    /** The head of the answer to the request that runs. */
    fun head(
        status: Int,
        length: Int,
        fields: List<Pair<String, String>> = emptyList(),
    )

    /** More of its content; the last of it lets the next request run. */
    fun piece(
        text: String,
        isLast: Boolean = false,
    )

    /** The connection is gone. */
    fun dies()
}

/** An [OneAtATime] of a version whose calls share a connection and wait for streams of it. */
interface OneStreamAtATime : OneAtATime {
    /** The request that runs is over with [text], and its server allows no stream from here on, though it is there. */
    fun lastPieceAndNoMoreStreams(text: String)
}

/**
 * What a call does, as its followers are told, and when its silence limit runs: one table for every HTTP version. The versions differ in one
 * thing, [OneAtATime]: a second HTTP/1.1 call waits for the connection, a second HTTP/2 or HTTP/3 call for a stream.
 */
abstract class CallStatesSuite {
    /** Runs [script] against a new client whose settings are [settings] of the version's own. */
    protected abstract fun served(
        settings: (HttpSettings) -> HttpSettings = { it },
        script: suspend Told.() -> Unit,
    ): TestResult

    /** What the follower of one call was told, in order. */
    class Seen {
        val states = ArrayList<CallState>()
        val calls = LinkedHashSet<CallProgress>()

        val call: CallProgress get() = calls.single()
        val now: CallState get() = call.state

        val track: CallTracking =
            CallTracking.Default.onState { call, state ->
                calls.add(call)
                states.add(state)
            }

        fun kinds(): List<String> = states.map { if (it is CallState.Ended.Failed) "Ended.Failed" else "$it" }
    }

    class Told(
        val scope: CoroutineScope,
        val server: OneAtATime,
    ) {
        private val isStream = server.version != HttpVersion.Http11

        /** What a second call waits for. */
        val queued: CallState get() = if (isStream) CallState.Queued.ForStream else CallState.Queued.ForConnection

        /** The states of a call that needs its own dial, up to the point where its request goes out. */
        val dialled: List<String> get() = listOf("Queued.ForApp", "InFlight.Connecting.Dialing") + stream

        /** And of one that finds the connection there. */
        val warm: List<String> get() = listOf("Queued.ForApp") + stream
        val stream: List<String> get() = if (isStream) listOf("Queued.ForStream") else emptyList()

        fun get(
            seen: Seen,
            with: (HttpRequest) -> HttpRequest = { it },
        ): Deferred<HttpResult<String>> =
            scope
                .async { server.http.send(with(HttpRequest.of(Method.Get, server.url)), Bodies.Text, seen.track) }
                .also { server.pass() }

        fun answer(text: String) {
            server.head(200, text.length)
            server.piece(text, isLast = true)
            server.pass()
        }

        /** The connection is up and has answered a call. */
        suspend fun used() {
            val first = get(Seen())
            server.comesUp()
            answer("0")
            assertIs<HttpResult.Success<*>>(first.await())
        }
    }

    // ── the states ───────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aCallIsToldEachStepOnce() =
        served {
            val seen = Seen()
            val call = get(seen)
            assertEquals(dialled.take(2), seen.kinds())
            server.pass(300.milliseconds)
            server.comesUp()
            assertEquals(dialled + "InFlight.AwaitingResponse.Head", seen.kinds())
            assertEquals(300.milliseconds, seen.call.stateSince)
            server.pass(2.seconds)
            assertEquals(2_300.milliseconds, seen.call.elapsed)
            server.head(200, 4)
            server.piece("ab")
            server.pass()
            assertSame(CallState.InFlight.Downloading.Content, seen.now)
            assertEquals(2L, seen.call.download.received.inWholeBytes)
            assertEquals(TransferTotal.Known(4.bytes), seen.call.download.total)
            server.piece("cd", isLast = true)
            server.pass()
            assertIs<HttpResult.Success<*>>(call.await())
            assertEquals(
                dialled + listOf("InFlight.AwaitingResponse.Head", "InFlight.Downloading.Content", "Ended.Completed(200)"),
                seen.kinds(),
            )
            assertEquals(1, seen.call.attempts)
            assertEquals(server.version, assertIs<CallConnection.New>(seen.call.connection).version)
            assertSame(TransferCallback.Done, seen.call.callback)
            server.pass(1.minutes)
            assertEquals(2_300.milliseconds, seen.call.elapsed, "a call that is over grows no older")
        }

    @Test
    fun aCallOnAConnectionThatIsThereNeverConnects() =
        served {
            used()
            val seen = Seen()
            val call = get(seen)
            answer("ok")
            call.await().let { }
            assertEquals(
                warm + listOf("InFlight.AwaitingResponse.Head", "InFlight.Downloading.Content", "Ended.Completed(200)"),
                seen.kinds(),
            )
            assertEquals(server.version, assertIs<CallConnection.Reused>(seen.call.connection).version)
        }

    @Test
    fun anUploadIsSendingUntilItsLastByteIsOut() =
        served {
            used()
            val gate = CompletableDeferred<Unit>()
            val seen = Seen()
            val call = scope.async { server.http.send(upload(gate), Bodies.Text, seen.track) }
            server.pass()
            assertSame(CallState.InFlight.Uploading.Content, seen.now)
            assertEquals(5L, seen.call.upload.sent.inWholeBytes)
            gate.complete(Unit)
            server.pass()
            assertSame(CallState.InFlight.AwaitingResponse.Head, seen.now)
            answer("ok")
            call.await().let { }
            assertEquals(
                warm +
                    listOf(
                        "InFlight.Uploading.Content",
                        "InFlight.AwaitingResponse.Head",
                        "InFlight.Downloading.Content",
                        "Ended.Completed(200)",
                    ),
                seen.kinds(),
            )
        }

    @Test
    fun anAnswerThatComesWhileTheRequestIsWrittenIsBothAtOnce() =
        served {
            used()
            val gate = CompletableDeferred<Unit>()
            val seen = Seen()
            val call = scope.async { server.http.send(upload(gate), Bodies.Text, seen.track) }
            server.pass()
            server.head(200, 2)
            server.pass()
            assertSame(CallState.InFlight.Downloading.WhileUploading, seen.now)
            gate.complete(Unit)
            server.pass()
            assertSame(CallState.InFlight.Downloading.Content, seen.now)
            server.piece("ok", isLast = true)
            server.pass()
            assertIs<HttpResult.Success<*>>(call.await())
            assertEquals(1, seen.states.count { it is CallState.Ended })
        }

    @Test
    fun aRedirectGoesBackUpTheListAndCountsTheAttempt() =
        served {
            used()
            val seen = Seen()
            val call = get(seen)
            server.head(302, 0, listOf("location" to "/there"))
            server.piece("", isLast = true)
            server.pass()
            assertEquals(2, seen.call.attempts)
            assertSame(CallState.InFlight.AwaitingResponse.Head, seen.now)
            answer("ok")
            assertIs<HttpResult.Success<*>>(call.await())
            assertEquals(CallState.Ended.Completed::class, seen.now::class)
            assertEquals(1, seen.states.count { it is CallState.Ended })
            assertEquals(2, seen.states.count { it is CallState.InFlight.AwaitingResponse })
        }

    @Test
    fun anAnswerThatSaysNoIsAnAnswer() =
        served {
            used()
            val seen = Seen()
            val call = get(seen)
            server.head(404, 0)
            server.piece("", isLast = true)
            server.pass()
            call.await().let { }
            assertEquals(Status(404), assertIs<CallState.Ended.Completed>(seen.now).status)
        }

    @Test
    fun aBlockThatReadsTheAnswerIsReceivingUntilItReturns() =
        served {
            used()
            val seen = Seen()
            val back = CompletableDeferred<Unit>()
            val call =
                scope.async {
                    server.http.send(HttpRequest.of(Method.Get, server.url), seen.track) {
                        body.readEach { skip() }
                        back.await()
                    }
                }
            server.pass()
            answer("ok")
            assertSame(CallState.InFlight.Downloading.Content, seen.now)
            back.complete(Unit)
            server.pass()
            call.await().let { }
            assertIs<CallState.Ended.Completed>(seen.now)
        }

    @Test
    fun aBlockThatThrowsIsNoCancelAndNoFailure() =
        served {
            used()
            val seen = Seen()
            val call =
                scope.async {
                    assertFailsWith<IllegalStateException> {
                        server.http.send(HttpRequest.of(Method.Get, server.url), seen.track) { error("the app's own") }
                    }
                }
            server.pass()
            server.head(200, 2)
            server.pass()
            assertSame<Throwable>(call.await(), assertIs<CallState.Ended.Threw>(seen.now).error)
            assertEquals(1, seen.states.count { it is CallState.Ended })
        }

    @Test
    fun aBlockThatLeavesSomeOfTheAnswerUnreadCompletesTheCall() =
        readsNothingOfIt { http, seen, url ->
            http.send(HttpRequest.of(Method.Get, url), seen.track) { }.let { }
        }

    @Test
    fun soDoesOneThatReturnsFromTheFunctionAroundTheCall() = readsNothingOfIt { http, seen, url -> returnsFromInside(http, seen, url) }

    private suspend fun returnsFromInside(
        http: HttpClient,
        seen: Seen,
        url: String,
    ) {
        http.send(HttpRequest.of(Method.Get, url), seen.track) { return }.let { }
    }

    private fun readsNothingOfIt(get: suspend (HttpClient, Seen, String) -> Unit): TestResult =
        served {
            used()
            val seen = Seen()
            val call = scope.async { get(server.http, seen, server.url) }
            server.pass()
            server.head(200, 40_000)
            server.pass()
            call.await()
            assertEquals(Status(200), assertIs<CallState.Ended.Completed>(seen.now).status)
            assertEquals(1, seen.states.count { it is CallState.Ended })
        }

    @Test
    fun aStepThatThrowsIsToldAsWhatItIs() =
        served {
            val seen = Seen()
            val request = HttpRequest.of(Method.Get, server.url).withStep { _, _ -> error("the app's own") }
            val thrown = assertFailsWith<IllegalStateException> { server.http.send(request, Bodies.Text, seen.track) }
            assertSame<Throwable>(thrown, assertIs<CallState.Ended.Threw>(seen.now).error)
            assertSame(CallState.Queued.ForApp, seen.states.first())
            assertEquals(2, seen.states.size)
        }

    @Test
    fun aCallbackThatThrowsEndsItselfAndNotTheCall() =
        served {
            used()
            val calls = ArrayList<CallProgress>()
            val track =
                CallTracking.Default.onState { call, _ ->
                    calls.add(call)
                    error("the app's own")
                }
            val call = scope.async { server.http.send(HttpRequest.of(Method.Get, server.url), Bodies.Text, track) }
            server.pass()
            answer("ok")
            assertIs<HttpResult.Success<*>>(call.await())
            assertIs<TransferCallback.Threw>(calls.single().callback)
            assertIs<CallState.Ended.Completed>(calls.single().state, "who polls goes on")
        }

    @Test
    fun aRequestWithNoUrlIsOverAtOnce() =
        served {
            val seen = Seen()
            assertIs<HttpResult.NotSent>(server.http.send(HttpRequest.of(Method.Get, "no url"), Bodies.Text, seen.track))
            assertEquals(listOf("Queued.ForApp", "Ended.Failed"), seen.kinds())
        }

    @Test
    fun aWriterThatThrowsEndsItsCallAsWhatItsCallerGets() =
        served {
            used()
            val seen = Seen()
            val request =
                HttpRequest.of(Method.Post, server.url).withContent(
                    HttpContent.streamed("text/plain", TransferTotal.Known(10.bytes)) {
                        write { writeText("first") }.let { }
                        error("the app's own")
                    },
                )
            val call = scope.async { assertFailsWith<IllegalStateException> { server.http.send(request, Bodies.Text, seen.track) } }
            server.pass()
            assertSame<Throwable>(call.await(), assertIs<CallState.Ended.Threw>(seen.now).error)
            assertEquals(1, seen.states.count { it is CallState.Ended })
        }

    @Test
    fun aDialIsNoAttemptAndNoConnectionYet() =
        served({ it.withConnect(ConnectLimit.After.of(1.minutes)) }) {
            val seen = Seen()
            val call = get(seen)
            assertSame(CallState.InFlight.Connecting.Dialing, seen.now)
            assertEquals(0, seen.call.attempts)
            assertSame(CallConnection.None, seen.call.connection)
            server.comesUp()
            assertEquals(1, seen.call.attempts)
            assertIs<CallConnection.New>(seen.call.connection)
            answer("ok")
            call.await().let { }
        }

    @Test
    fun contentThatIsSentAgainCountsAgainInTheTotalToo() =
        served {
            used()
            val seen = Seen()
            val request = HttpRequest.of(Method.Post, server.url).withContent(HttpContent.of(Bodies.PlainText, "12345"))
            val call = scope.async { server.http.send(request, Bodies.Text, seen.track) }
            server.pass()
            assertEquals(5L to TransferTotal.Known(5.bytes), seen.call.upload.sent.inWholeBytes to seen.call.upload.total)
            server.head(307, 0, listOf("location" to "/there"))
            server.piece("", isLast = true)
            server.pass()
            assertEquals(2, seen.call.attempts)
            assertEquals(10L to TransferTotal.Known(10.bytes), seen.call.upload.sent.inWholeBytes to seen.call.upload.total)
            answer("ok")
            assertIs<HttpResult.Success<*>>(call.await())
        }

    @Test
    fun theCountersOfACallThatIsSentAgainEndWithTheCallAndNotWithTheFirstAnswer() =
        served {
            used()
            val seen = Seen()
            var ends = 0
            val track = seen.track.onDownload { if (it.state is TransferState.Over) ends++ }
            val call = scope.async { server.http.send(HttpRequest.of(Method.Get, server.url), Bodies.Text, track) }
            server.pass()
            // Misdirected: the client asks again on another connection.
            server.head(421, 2)
            server.piece("no", isLast = true)
            server.pass()
            assertSame(CallState.InFlight.Connecting.Dialing, seen.now)
            assertSame(TransferState.Moving, seen.call.download.state)
            assertEquals(0, ends)
            server.comesUp()
            answer("ok")
            assertIs<HttpResult.Success<*>>(call.await())
            assertEquals(1, ends)
            assertEquals(4L to TransferTotal.Known(4.bytes), seen.call.download.received.inWholeBytes to seen.call.download.total)
        }

    // ── waiting, and the silence limit ───────────────────────────────────────────────────────────────────────────

    @Test
    fun aCallThatWaitsItsTurnIsNotCutForTheServersSilence() =
        served {
            used()
            val running = get(Seen()) { it.withSilence(Silence.Off) }
            val seen = Seen()
            val waits = get(seen)
            assertSame(queued, seen.now)
            server.head(200, 13)
            // The server is there, and busy with the first: a byte every 9 s for two minutes.
            repeat(12) {
                server.pass(9.seconds)
                server.piece("x")
            }
            server.pass()
            assertFalse(waits.isCompleted, "never sent, so no server is silent about it")
            assertSame(queued, seen.now)
            server.piece("x", isLast = true)
            server.pass()
            running.await().let { }
            assertSame(CallState.InFlight.AwaitingResponse.Head, seen.now)
            answer("ok")
            assertEquals("ok", assertIs<HttpResult.Success<String>>(waits.await()).value)
            assertIs<CallConnection.Reused>(seen.call.connection)
        }

    @Test
    fun itsLimitBeginsWithItsTurn() =
        served {
            used()
            val running = get(Seen()) { it.withSilence(Silence.Off) }
            val seen = Seen()
            val waits = get(seen)
            server.head(200, 2)
            server.pass(8.seconds)
            server.piece("ok", isLast = true)
            server.pass()
            running.await().let { }
            server.pass(9.seconds)
            assertFalse(waits.isCompleted, "9 s of its own, whatever it waited before")
            server.pass(1.seconds)
            val silent = assertIs<Silent>(assertIs<HttpResult.NoResponse>(waits.await()).why)
            assertEquals(SilentWait.Head, silent.wait)
            assertSame(silent, assertIs<CallState.Ended.Failed>(seen.now).why)
        }

    @Test
    fun aDialIsNotTheServersSilenceEither() =
        served({ it.withConnect(ConnectLimit.After.of(1.minutes)) }) {
            val seen = Seen()
            val call = get(seen)
            server.pass(25.seconds)
            assertFalse(call.isCompleted, "the dial has a limit of its own")
            assertSame(CallState.InFlight.Connecting.Dialing, seen.now)
            server.comesUp()
            server.pass(9.seconds)
            answer("ok")
            assertIs<HttpResult.Success<*>>(call.await())
        }

    @Test
    fun theLimitOfThePoolStillEndsTheWait() =
        served({ it.withPool(it.pool.withWait(Deadline.Within(20.seconds))) }) {
            used()
            val running = get(Seen()) { it.withSilence(Silence.Off) }
            val seen = Seen()
            val waits = get(seen)
            server.head(200, 4)
            server.piece("x")
            server.pass(19.seconds)
            assertFalse(waits.isCompleted)
            server.pass(1.seconds)
            assertIs<RequestNotSent.AllBusy>(assertIs<HttpResult.NotSent>(waits.await()).why)
            assertIs<RequestNotSent.AllBusy>(assertIs<CallState.Ended.Failed>(seen.now).why)
            running.cancel()
            server.pass()
        }

    @Test
    fun aCallThatIsCancelledAsItWaitsIsLeftAndSendsNothing() =
        served {
            used()
            val running = get(Seen()) { it.withSilence(Silence.Off) }
            val seen = Seen()
            val waits = get(seen)
            val next = Seen()
            val after = get(next)
            waits.cancel()
            server.pass()
            assertSame(CallState.Ended.Cancelled, seen.now)
            assertEquals(1, seen.states.count { it is CallState.Ended })
            assertIs<TransferState.Over>(seen.call.download.state)
            answer("1")
            running.await().let { }
            answer("2")
            assertEquals("2", assertIs<HttpResult.Success<String>>(after.await()).value, "the place in the line is the next one's")
            assertIs<CallState.Ended.Completed>(next.now)
        }

    @Test
    fun theCountersOfACallThatIsCancelledEndToo() =
        served {
            used()
            var last: TransferState = TransferState.Moving
            var ends = 0
            val seen = Seen()
            val track =
                seen.track.onDownload {
                    last = it.state
                    if (it.state is TransferState.Over) ends++
                }
            val call = scope.async { server.http.send(HttpRequest.of(Method.Get, server.url), Bodies.Text, track) }
            server.pass()
            server.head(200, 4)
            server.piece("ab")
            server.pass()
            assertSame(TransferState.Moving, last)
            call.cancel()
            server.pass()
            assertSame(CallState.Ended.Cancelled, seen.now)
            assertIs<TransferState.Over>(last, "who polls until it is over would poll for ever")
            assertEquals(1, ends)
            assertEquals(2L, seen.call.download.received.inWholeBytes)
        }

    @Test
    fun aCallThatWaitsAsItsConnectionDiesGoesOnAnotherAtOnce() =
        served {
            used()
            val running = get(Seen()) { it.withSilence(Silence.Off) }
            val seen = Seen()
            val waits = get(seen)
            server.head(200, 4)
            server.piece("x")
            server.pass()
            server.dies()
            server.pass()
            running.await().let { }
            assertSame(CallState.InFlight.Connecting.Dialing, seen.now, "at once, with no limit run out")
            server.comesUp()
            answer("ok")
            assertEquals("ok", assertIs<HttpResult.Success<String>>(waits.await()).value)
            assertIs<CallConnection.New>(seen.call.connection)
        }

    private fun Told.upload(gate: CompletableDeferred<Unit>): HttpRequest =
        HttpRequest.of(Method.Post, server.url).withContent(
            HttpContent.streamed("text/plain", TransferTotal.Known(10.bytes)) {
                write { writeText("first") }.let { }
                gate.await()
                write { writeText("later") }.let { }
            },
        )
}

/** What only a version with streams can do to a call: a server that is there and never allows one. */
abstract class StreamStatesSuite : CallStatesSuite() {
    private fun Told.noMoreStreams(text: String) = (server as OneStreamAtATime).lastPieceAndNoMoreStreams(text)

    @Test
    fun aStreamThatOnlyTheServerCanGiveIsWaitedForAsLongAsItsSilence() =
        served {
            used()
            val running = get(Seen())
            val seen = Seen()
            val waits = get(seen)
            server.head(200, 2)
            server.pass(5.seconds)
            noMoreStreams("ok")
            server.pass()
            assertIs<HttpResult.Success<*>>(running.await())
            server.pass(9.seconds)
            assertFalse(waits.isCompleted, "9 s since the last stream here ended")
            assertSame(CallState.Queued.ForStream, seen.now)
            server.pass(1.seconds)
            assertTrue(waits.isCompleted, "no call here has a stream that could end: the wait is the server's, and it would never end")
            val notSent = assertIs<HttpResult.NotSent>(waits.await())
            assertEquals(HttpBusy.Streams, assertIs<RequestNotSent.AllBusy>(notSent.why).what)
            assertSame(Wait.Unstated, assertIs<FailureKind.Busy>(notSent.kind).wait, "nobody told a time")
            assertIs<RequestNotSent.AllBusy>(assertIs<CallState.Ended.Failed>(seen.now).why)
        }

    @Test
    fun eachCallThatComesLaterWaitsItsOwnLimit() =
        served {
            used()
            val running = get(Seen())
            server.head(200, 2)
            noMoreStreams("ok")
            server.pass()
            running.await().let { }
            val first = get(Seen())
            server.pass(6.seconds)
            val second = get(Seen())
            server.pass(4.seconds)
            assertIs<HttpResult.NotSent>(first.await())
            assertFalse(second.isCompleted)
            server.pass(6.seconds)
            assertIs<HttpResult.NotSent>(second.await())
        }

    @Test
    fun aCallWithNoLimitWaitsOn() =
        served {
            used()
            val running = get(Seen())
            server.head(200, 2)
            noMoreStreams("ok")
            server.pass()
            running.await().let { }
            val seen = Seen()
            val waits = get(seen) { it.withSilence(Silence.Off) }
            // A live server is asked for a sign of life meanwhile, and a dead one is another test's.
            server.pass(9.seconds)
            assertSame(CallState.Queued.ForStream, seen.now)
            waits.cancel()
            server.pass()
            assertSame(CallState.Ended.Cancelled, seen.now)
        }
}
