@file:OptIn(ExperimentalCoroutinesApi::class, HttpBindingApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.bytes
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.api.HttpResultOr
import com.ditchoom.http.api.SuccessStatus
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.http.client.whole.CallStatesSuite.Seen
import com.ditchoom.io.readEach
import com.ditchoom.io.within
import com.ditchoom.sansio.TransferState
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.testkit.MachineHarness
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/** What the follower of a call through an [HttpOrigin] is told, whose interceptors answer, wait, try again and give up. */
class OriginCallStatesTest {
    private val here = RequestTarget("/x")
    private val route = Route(Method.Get, ReplaySafety.Safe)

    /** Runs [act] as an interceptor of every call. */
    private abstract class Acts : Interceptor {
        abstract suspend fun <R> act(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R>

        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> = act(call, attempt)
    }

    private object PassesOn : Acts() {
        override suspend fun <R> act(
            call: CallInfo,
            attempt: Attempt<R>,
        ) = attempt.run()
    }

    /** Answers from a cache when [asksFirst] says that the server is not asked, or once it failed. */
    private class Cache(
        private val asksFirst: Boolean,
    ) : Acts() {
        @Suppress("UNCHECKED_CAST")
        override suspend fun <R> act(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            if (asksFirst) attempt.run().let { if (it is CallResult.Ok) return it }
            return call.answered("kept" as R, SuccessStatus.Ok)
        }
    }

    /** Waits 5 s after a failure and runs the call once more. */
    private class Again(
        private val rig: ClientRig,
    ) : Acts() {
        override suspend fun <R> act(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            val first = attempt.run()
            if (first is CallResult.Ok) return first
            rig.clock.within(5.seconds, { }) { awaitCancellation() }
            return attempt.run()
        }
    }

    /** Gives a run 2 s, and then runs the call again. */
    private class Impatient(
        private val rig: ClientRig,
    ) : Acts() {
        @Suppress("UNCHECKED_CAST")
        override suspend fun <R> act(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            var got: Any = this
            rig.clock.within(2.seconds, { }) { got = attempt.run() }
            return if (got === this) attempt.run() else got as CallResult<R>
        }
    }

    private object Throws : Acts() {
        override suspend fun <R> act(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> = error("the app's own")
    }

    private fun MachineHarness.answers(
        status: Int,
        text: String,
    ) = feed("HTTP/1.1 $status X\r\ncontent-length: ${text.length}\r\n\r\n$text")

    private fun origin(
        interceptor: Interceptor,
        rig: ClientRig,
    ) = rig.http.at(PLAIN).intercept(interceptor)

    private fun TestScope.up(rig: ClientRig): MachineHarness = rig.link(PLAIN).also { runCurrent() }

    private val asked =
        listOf("Queued.ForApp", "InFlight.Connecting.Dialling", "InFlight.AwaitingResponse.Head", "InFlight.Downloading.Content")

    @Test
    fun anInterceptorThatPassesTheCallOnChangesNothing() =
        runTest {
            val rig = ClientRig()
            val seen = Seen()
            val call = async { origin(PassesOn, rig).get(here, Bodies.Text, seen.track) }
            runCurrent()
            up(rig).answers(200, "ok")
            runCurrent()
            assertEquals("ok", call.await().success())
            assertEquals(asked + "Ended.Completed(200)", seen.kinds())
            assertEquals(1, seen.call.attempts)
            rig.cut()
        }

    @Test
    fun anAnswerOfACacheHasNoAttemptAndNoConnection() =
        runTest {
            val rig = ClientRig()
            val seen = Seen()
            assertEquals("kept", origin(Cache(asksFirst = false), rig).get(here, Bodies.Text, seen.track).success())
            assertEquals(listOf("Queued.ForApp", "Ended.Completed(200)"), seen.kinds())
            assertEquals(0, seen.call.attempts)
            assertSame(CallConnection.None, seen.call.connection)
            assertIs<TransferState.Over>(seen.call.download.state)
            rig.cut()
        }

    @Test
    fun oneThatStandsInForAFailureSaysWhatWasTried() =
        runTest {
            val rig = ClientRig()
            val seen = Seen()
            val call = async { origin(Cache(asksFirst = true), rig).get(here, Bodies.Text, seen.track) }
            runCurrent()
            up(rig).answers(503, "no")
            runCurrent()
            assertEquals("kept", call.await().success())
            assertEquals(asked + listOf("Queued.ForApp", "Ended.Completed(200)"), seen.kinds())
            assertEquals(1, seen.call.attempts)
            assertEquals(HttpVersion.Http11, assertIs<CallConnection.New>(seen.call.connection).version, "the last one, once it is over")
            rig.cut()
        }

    @Test
    fun aCallThatWaitsToBeTriedAgainIsQueuedAndItsCountersGoOn() =
        runTest {
            val rig = ClientRig()
            val seen = Seen()
            var ends = 0
            val track = seen.track.onDownload { if (it.state is TransferState.Over) ends++ }
            val call = async { origin(Again(rig), rig).get(here, Bodies.Text, track) }
            runCurrent()
            val link = up(rig)
            link.answers(503, "later")
            runCurrent()
            pass(rig, 4.seconds)
            assertSame(CallState.Queued.ForApp, seen.now)
            assertSame(CallConnection.None, seen.call.connection, "none has it now")
            assertSame(TransferState.Moving, seen.call.download.state)
            pass(rig, 1.seconds)
            assertSame(CallState.InFlight.AwaitingResponse.Head, seen.now)
            assertEquals(2, seen.call.attempts)
            link.answers(200, "0123456789")
            runCurrent()
            assertEquals("0123456789", call.await().success())
            assertEquals(
                asked + listOf("Queued.ForApp", "InFlight.AwaitingResponse.Head", "InFlight.Downloading.Content", "Ended.Completed(200)"),
                seen.kinds(),
            )
            assertIs<CallConnection.Reused>(seen.call.connection)
            assertEquals(1, ends)
            assertEquals(15L to TransferTotal.Known(15.bytes), seen.call.download.received.inWholeBytes to seen.call.download.total)
            rig.cut()
        }

    @Test
    fun anAttemptTheInterceptorLeftSaysNothingAboutTheNext() =
        runTest {
            val rig = ClientRig()
            val seen = Seen()
            val call =
                async {
                    rig.http
                        .at(A)
                        .intercept(Impatient(rig))
                        .get(here, Bodies.Text, seen.track)
                }
            runCurrent()
            val peer = peer(rig, A)
            peer.head(1)
            peer.data(1, "ab")
            runCurrent()
            assertSame(CallState.InFlight.Downloading.Content, seen.now)
            pass(rig, 2.seconds)
            assertEquals(2, seen.call.attempts)
            assertSame(CallState.InFlight.AwaitingResponse.Head, seen.now)
            // It crossed the reset on its way.
            peer.data(1, "cd")
            runCurrent()
            assertSame(CallState.InFlight.AwaitingResponse.Head, seen.now)
            assertEquals(2L, seen.call.download.received.inWholeBytes)
            peer.head(3)
            peer.data(3, "ok", end = true)
            runCurrent()
            assertEquals("ok", call.await().success())
            assertIs<CallState.Ended.Completed>(seen.now)
            assertEquals(1, seen.states.count { it is CallState.Ended })
            assertIs<TransferState.Over>(seen.call.download.state)
            rig.cut()
        }

    @Test
    fun anInterceptorThatThrowsIsTheAppsOwnCode() =
        runTest {
            val rig = ClientRig()
            val seen = Seen()
            val thrown = assertFailsWith<IllegalStateException> { origin(Throws, rig).get(here, Bodies.Text, seen.track) }
            assertSame<Throwable>(thrown, assertIs<CallState.Ended.Threw>(seen.now).error)
            assertEquals(2, seen.states.size)
            rig.cut()
        }

    @Test
    fun aCallThatIsCancelledUnderItsInterceptorsEndsOnce() =
        runTest {
            val rig = ClientRig()
            val seen = Seen()
            val call = async { origin(Again(rig), rig).get(here, Bodies.Text, seen.track) }
            runCurrent()
            up(rig)
            call.cancelAndJoin()
            assertSame(CallState.Ended.Cancelled, seen.now)
            assertEquals(1, seen.states.count { it is CallState.Ended })
            assertIs<TransferState.Over>(seen.call.download.state)
            rig.cut()
        }

    @Test
    fun aBlockOfAnOriginIsFollowedToo() =
        runTest {
            val rig = ClientRig()
            val seen = Seen()
            val call = async { origin(PassesOn, rig).get(here, seen.track) { body.readEach { skip() } } }
            runCurrent()
            up(rig).answers(200, "ok")
            runCurrent()
            call.await().success()
            assertEquals(asked + "Ended.Completed(200)", seen.kinds())
            assertEquals(2L, seen.call.download.received.inWholeBytes)
            rig.cut()
        }

    // ── what a generated method calls ────────────────────────────────────────────────────────────────────────────

    @Test
    fun aBindingThatAnswersAnOutcomeIsToldTheStatusToo() =
        runTest {
            for (status in listOf(201, 404, 503)) {
                val rig = ClientRig()
                val seen = Seen()
                val call =
                    async {
                        rig.http
                            .at(PLAIN)
                            .call(route, seen.track) { path("/x") }
                            .read(Bodies.Text)
                    }
                runCurrent()
                up(rig).answers(status, "ok")
                runCurrent()
                call.await().let { }
                assertEquals("Ended.Completed($status)", seen.kinds().last())
                assertEquals(1, seen.states.count { it is CallState.Ended })
                rig.cut()
            }
        }

    @Test
    fun aRefusalOfTheAppsOwnTypeIsAnAnswer() =
        runTest {
            val rig = ClientRig()
            val seen = Seen()
            val declared: Map<Int, DeclaredStatus<String>> = mapOf(409 to DeclaredStatus.Fixed("taken"))
            val call =
                async {
                    rig.http
                        .at(PLAIN)
                        .call(route, seen.track) { path("/x") }
                        .readResultOr(Bodies.Text, declared)
                }
            runCurrent()
            up(rig).answers(409, "")
            runCurrent()
            assertEquals("taken", assertIs<HttpResultOr.Refused<String>>(call.await()).error)
            assertEquals(Status(409), assertIs<CallState.Ended.Completed>(seen.now).status)
            rig.cut()
        }

    @Test
    fun aRequestThatIsNeverBuiltEndsItsCall() =
        runTest {
            val rig = ClientRig()
            val seen = Seen()
            assertFailsWith<IllegalStateException> {
                rig.http
                    .at(PLAIN)
                    .call(route, seen.track) { error("the app's own") }
                    .read(Bodies.Text)
                    .let { }
            }.let { }
            assertEquals(2, seen.states.size)
            assertIs<CallState.Ended.Threw>(seen.now)
            rig.cut()
        }
}
