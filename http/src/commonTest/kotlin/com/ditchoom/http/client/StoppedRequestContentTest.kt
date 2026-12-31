@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.BegunCall
import com.ditchoom.http.CallEvents
import com.ditchoom.http.ClientConnection
import com.ditchoom.http.ClientConnector
import com.ditchoom.http.ConnectionStanding
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.ResponseLost
import com.ditchoom.http.Silent
import com.ditchoom.http.SilentWait
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.RawCode
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.TransferTotal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * A server that stops a request's content owes the answer still. The connection is a scripted one of HTTP/3, the version with such a stop;
 * the application never gives more of its content, so nothing but the stop starts the wait.
 */
class StoppedRequestContentTest {
    private class Scripted :
        ClientConnector,
        ClientConnection {
        val begun = CompletableDeferred<CallEvents>()
        private val over = CompletableDeferred<Failure>()

        override val version: HttpVersion get() = HttpVersion.Http3
        override val standing: ConnectionStanding get() = ConnectionStanding.Open

        override suspend fun connect(origin: Origin): Outcome<ClientConnection, RequestNotSent> = Outcome.ok(this)

        override fun begin(
            request: RequestHead,
            content: MessageContent,
            events: CallEvents,
        ): BegunCall {
            events.started()
            // As the lane does when the stream is open: the writer has nothing yet, so it is the application's turn.
            content.writeTo(NothingComes)
            begun.complete(events)
            return object : BegunCall {
                override fun contentReady() = Unit

                override fun leave() = events.ended(End.WeReset(RawCode(CANCELLED)), Fields.Empty)
            }
        }

        override fun letGo(lent: ReadBuffer) = Unit

        override suspend fun drain() = abort()

        override fun abort() = over.complete(End.WeFinished).let { }

        override suspend fun awaitEnd(): Failure = over.await()
    }

    private object NothingComes : ContentOutlet {
        override fun piece(piece: ByteSegments): Put = error("a piece")

        override fun finish(trailers: Fields): Put = error("an end")
    }

    private class Stopped(
        val rig: ClientRig,
        val events: CallEvents,
        val call: Deferred<HttpResult<Unit>>,
    )

    /** A call whose writer gave nothing yet, stopped after [quiet] of that. */
    private suspend fun TestScope.stopped(
        silence: Silence,
        quiet: Duration,
    ): Stopped {
        val server = Scripted()
        val rig = ClientRig { it.withConnector(server).withVersions(Versions.Http3First).withSilence(silence) }
        val never =
            HttpContent.streamed("text/plain", TransferTotal.Known(4.bytes)) {
                awaitCancellation()
            }
        val call = async { rig.http.send(HttpRequest.of(Method.Post, "https://a.test/up").withContent(never)) { } }
        val events = server.begun.await()
        pass(rig, quiet)
        assertFalse(call.isCompleted, "the application's own time is no silence")
        events.requestStopped(STOP)
        runCurrent()
        return Stopped(rig, events, call)
    }

    private fun TestScope.pass(
        rig: ClientRig,
        time: Duration,
    ) {
        rig.clock.advance(time.inWholeNanoseconds)
        runCurrent()
    }

    @Test
    fun theWaitForTheAnswerCountsFromTheStopAndNamesIt() =
        runTest {
            val s = stopped(Silence.Default, quiet = 25.seconds)
            pass(s.rig, 9.seconds)
            assertFalse(s.call.isCompleted, "9 s after the stop")
            pass(s.rig, 2.seconds)
            val silent = assertIs<Silent>(assertIs<HttpResult.NoResponse>(s.call.await()).why)
            assertEquals(SilentWait.HeadAfterStop(STOP), silent.wait)
            assertEquals(10.seconds, silent.limit)
            s.rig.cut()
        }

    @Test
    fun withoutALimitTheCallStaysUntilTheServerOrTheConnectionEndsIt() =
        runTest {
            for (end in listOf(End.PeerReset(STOP), End.Lost(LossKind.IdleTimeout))) {
                val s = stopped(Silence.Off, quiet = 1.hours)
                pass(s.rig, 10.hours)
                assertFalse(s.call.isCompleted)
                s.events.ended(end, Fields.Empty)
                runCurrent()
                assertEquals<Any>(end, assertIs<ResponseLost.ConnectionEnded>(assertIs<HttpResult.NoResponse>(s.call.await()).why).end)
                s.rig.cut()
            }
        }

    private companion object {
        const val CANCELLED = 0x10cL
        val STOP = RawCode(0x102)
    }
}
