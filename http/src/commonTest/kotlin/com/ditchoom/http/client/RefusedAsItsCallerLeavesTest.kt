@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.BegunCall
import com.ditchoom.http.CallEvents
import com.ditchoom.http.ClientConnection
import com.ditchoom.http.ClientConnector
import com.ditchoom.http.ConnectionStanding
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.Versions
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A server's GOAWAY refuses a request while its caller leaves. A request that was not processed is sent again on another connection,
 * but only for a caller that still waits. The connections are scripted ones of HTTP/3: each is over for new calls once it refused one,
 * and says of a call that is left what the HTTP/3 lane says under such a GOAWAY, that it was not processed.
 */
class RefusedAsItsCallerLeavesTest {
    private class Server : ClientConnector {
        /** Every request that was begun, on whichever connection, oldest first. */
        val begun = ArrayList<Request>()
        var dials = 0

        override val version: HttpVersion get() = HttpVersion.Http3

        override suspend fun connect(origin: Origin): Outcome<ClientConnection, RequestNotSent> {
            dials++
            return Outcome.ok(Connection(begun))
        }
    }

    private class Request(
        private val on: Connection,
        private val events: CallEvents,
    ) : BegunCall {
        var left = false
            private set
        private var told = false

        fun refused() {
            on.goAway()
            if (told) return
            told = true
            events.notProcessed(NotProcessed(EndCode.None))
        }

        override fun contentReady() = Unit

        override fun leave() {
            left = true
            refused()
        }
    }

    private class Connection(
        private val begun: ArrayList<Request>,
    ) : ClientConnection {
        private val over = CompletableDeferred<Failure>()
        private var stands: ConnectionStanding = ConnectionStanding.Open

        override val version: HttpVersion get() = HttpVersion.Http3
        override val standing: ConnectionStanding get() = stands

        fun goAway() {
            stands = ConnectionStanding.Draining
        }

        override fun begin(
            request: RequestHead,
            content: MessageContent,
            events: CallEvents,
        ): BegunCall {
            events.started()
            return Request(this, events).also { begun.add(it) }
        }

        override fun letGo(lent: ReadBuffer) = Unit

        override suspend fun drain() = abort()

        override fun abort() = over.complete(End.WeFinished).let { }

        override suspend fun awaitEnd(): Failure = over.await()
    }

    private val url = "https://a.test/x"
    private val server = Server()
    private val rig = ClientRig { it.withConnector(server).withVersions(Versions.Only(HttpVersion.Http3)) }

    @Test
    fun aCallThatIsCancelledUnderAGoAwayIsNotSentAgain() =
        runTest {
            val call = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            call.cancel()
            runCurrent()
            assertTrue(server.begun.single().left, "the one request was left, and no other begun")
            assertEquals(1, server.dials, "nobody dialled for a caller that is gone")
            rig.cut()
        }

    /** The refusal is told first, and the caller is cancelled before it ran on with it. */
    @Test
    fun aCallThatIsCancelledAsItsRefusalReachesItIsNotSentAgain() =
        runTest {
            val call = async { rig.http.get(url, Bodies.Text) }
            runCurrent()
            server.begun.single().refused()
            call.cancel()
            runCurrent()
            assertEquals(1, server.begun.size)
            assertEquals(1, server.dials)
            rig.cut()
        }

    /** One deadline holds for both sends: the second has the time that is left, and nothing is sent once it passed. */
    @Test
    fun aRefusedCallIsSentAgainWithinTheTimeThatIsLeftAndNotAfterIt() =
        runTest {
            val call = async { withTimeoutOrNull(1.seconds) { rig.http.get(url, Bodies.Text) } }
            runCurrent()
            advanceTimeBy(600.milliseconds)
            server.begun.single().refused()
            runCurrent()
            assertEquals(2, server.begun.size, "sent again")
            advanceTimeBy(399.milliseconds)
            runCurrent()
            assertTrue(!call.isCompleted, "999 ms since the call began")
            advanceTimeBy(2.milliseconds)
            runCurrent()
            assertEquals(null, call.await(), "1 s since the call began, not since it was sent again")
            assertTrue(server.begun.last().left)
            assertEquals(2, server.begun.size, "the deadline passed: not sent a third time")
            assertEquals(2, server.dials)
            rig.cut()
        }

    @Test
    fun aCallWhoseDeadlinePassesUnderAGoAwayIsNotSentAgain() =
        runTest {
            val call = async { withTimeoutOrNull(1.seconds) { rig.http.get(url, Bodies.Text) } }
            advanceTimeBy(1001.milliseconds)
            runCurrent()
            assertEquals(null, call.await())
            assertTrue(server.begun.single().left)
            assertEquals(1, server.dials)
            rig.cut()
        }
}
