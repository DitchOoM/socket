@file:OptIn(InternalHttpApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, ExperimentalHttpApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.BodyBound
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.ResponseContent
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields

/** The server's stream table: one [ServerSlot] per stream the connection may run, and what a slot holds. */

/** One stream of the server connection: free while [id] is 0. Its [send] half is the response, its [receive] half the request. */
internal class ServerSlot : SendSide() {
    // The handler's side of the request: where content, its end and the exchange's end go.
    var events: RequestEvents = NoRequestEvents
    var contentEnded = Owed.No

    // The response, once the handler gave it: its head, its content, and whether it came; an interim head waiting to be written.
    var answered = Owed.No
    var head: ResponseHead = NoResponse.head
    var content: ResponseContent = ResponseContent.None
    var interim: ResponseHead = NoResponse.head
    var interimOwed = Owed.No

    // A response with no content whatever the handler gives: to HEAD, and a status that forbids it.
    var noContent = Owed.No

    var receive = Receive.Done
    var resetCode: H2Code = H2Code.NoError
    var receiveWindow = 0L
    var consumed = 0L
    var flow = Flow()
    var expected = BodyBound.None
    var received = 0L
}

internal val NoServerSlot = ServerSlot()

internal object NoRequestEvents : RequestEvents {
    override fun piece(content: ByteSegments) = content.close()

    override fun contentEnded(
        end: End,
        trailers: Fields,
    ) = Unit

    override fun ended(end: End) = Unit
}

internal object NoResponse {
    val head: ResponseHead = ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)
}
