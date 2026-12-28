@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.http.ExperimentalHttpApi::class,
    com.ditchoom.http.InternalHttpApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.sansio.EngineApi::class,
)

package com.ditchoom.http.h2.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.NamedFields
import com.ditchoom.http.Origin
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.End
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.OnThrow
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/** A stream's lane with content to send, over a connection that is not started: a test plays the connection. */
internal fun laneOver(memory: BufferFactory): StreamLane {
    val core =
        Http2Core(
            VirtualTransport(VirtualClock(), LinkInfo.ByteStream, 1 shl 16, memory),
            Origin.Https("example.test"),
            Http2Options.Default.withReadPolicy(Deadline.UntilClosed),
            OnThrow.Cut,
        )
    val request = RequestHead(Method.Post, RequestTarget("/"), HttpVersion.Http2, Fields.Empty)
    return StreamLane(core, Start.Plain(request, Built.Hosted(oneField(memory))), withBody = true)
}

internal fun oneField(memory: BufferFactory): FieldList = FieldList(memory).also { it.add(FieldName("x"), "y") }

/** A final answer, copied as it is taken. */
internal object OkHead : ReceivedHead {
    override val status: Status get() = Status.Ok
    override val version: HttpVersion get() = HttpVersion.Http2
    override val fields: NamedFields get() = throw UnsupportedOperationException()

    override fun toHead(factory: BufferFactory): ResponseHead = ResponseHead(status, version, oneField(factory))
}

class StreamLaneTest {
    /** Takes all that it is offered, and counts the fields after the content. */
    private class Outlet : ContentOutlet {
        var trailers = 0

        override fun piece(piece: ByteSegments): Put {
            piece.close()
            return Put.Taken
        }

        override fun finish(trailers: Fields): Put {
            this.trailers += trailers.size
            return Put.Taken
        }
    }

    /** RFC 9113 section 8.1: a server may answer whole before the request ended, and the rest of the request goes on. */
    @Test
    fun trailersThatGoOutAfterTheAnswerEndedAreAnsweredAsSent() =
        runTest {
            val memory = BufferFactory.managed()
            val lane = laneOver(memory)
            lane.head(OkHead)
            val closing = async(start = CoroutineStart.UNDISPATCHED) { lane.closeWrite(oneField(memory)) }
            lane.ended(End.PeerFinished, Fields.Empty)
            val out = Outlet()
            lane.writeTo(out)
            assertEquals(1, out.trailers)
            closing.await().fold({ }, { fail("the trailers went out, and their writer was told $it") })
        }
}
