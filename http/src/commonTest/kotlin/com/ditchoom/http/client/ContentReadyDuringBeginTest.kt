@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.BegunCall
import com.ditchoom.http.CallEvents
import com.ditchoom.http.ClientConnection
import com.ditchoom.http.ClientConnector
import com.ditchoom.http.ConnectionStanding
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.Versions
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.RawCode
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.TransferTotal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A lane that runs beside the caller can have the writer's first piece ready before the pool has the [BegunCall] of the attempt in hand
 * (the lane opens its stream and asks for the content while the caller's thread is still returning from [ClientConnection.begin]). The
 * wake that piece made reached nobody; a lane that waits for one, with the caller alone on the connection, waited for ever (HTTP/3 POST in
 * two pieces, one caller: `Silent(wait=Upload)` after ten seconds). The order is forced here: the wake comes inside `begin`.
 */
class ContentReadyDuringBeginTest {
    private class Scripted :
        ClientConnector,
        ClientConnection {
        val begun = CompletableDeferred<CallEvents>()
        var wakesAfterBegin = 0
        private var returned = false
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
            // The writer's piece is ready, and says so, before this returns.
            (events as Placement).contentReady()
            begun.complete(events)
            returned = true
            return object : BegunCall {
                override fun contentReady() {
                    if (returned) wakesAfterBegin++
                }

                override fun leave() = events.ended(End.WeReset(RawCode(0x10c)), Fields.Empty)
            }
        }

        override fun letGo(lent: ReadBuffer) = Unit

        override suspend fun drain() = abort()

        override fun abort() = over.complete(End.WeFinished).let { }

        override suspend fun awaitEnd(): Failure = over.await()
    }

    @Test
    fun aWakeMadeWhileTheLaneBeginsTheCallIsNotLost() =
        runTest {
            val server = Scripted()
            val rig = ClientRig { it.withConnector(server).withVersions(Versions.Http3First) }
            val content = HttpContent.streamed("text/plain", TransferTotal.Known(4.bytes)) { awaitCancellation() }
            val call = async { rig.http.send(HttpRequest.of(Method.Post, "https://a.test/up").withContent(content)) { } }
            server.begun.await()
            runCurrent()
            assertTrue(
                server.wakesAfterBegin > 0,
                "the content was ready while the lane began the call; the lane was never asked again, and waits for a wake that came",
            )
            call.cancel()
            rig.cut()
        }
}
