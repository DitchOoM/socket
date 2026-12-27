@file:OptIn(InternalHttpApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, ExperimentalHttpApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.BodyBound
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.MessageContent
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields

// The server's stream table: one [ServerSlot] per stream the connection may run, and what a slot holds.

/** One stream of the server connection: free while [id] is 0. Its [send] half is the response, its [receive] half the request. */
internal class ServerSlot : SendSide() {
    // The handler's side of the request: where content, its end and the exchange's end go.
    var events: RequestEvents = NoRequestEvents
    var contentEnded = Owed.No

    // The response, once the handler gave it: its head, its content, and whether it came; an interim head waiting to be written.
    var answered = Owed.No
    var head: ResponseHead = NoResponse.head
    var content: MessageContent = MessageContent.None
    var interim: ResponseHead = NoResponse.head
    var interimOwed = Owed.No

    // A response with no content whatever the handler gives: to HEAD, and a status that forbids it.
    var noContent = Owed.No

    var receive = Receive.Done

    // A CONNECT or an extended CONNECT: each direction ends alone (RFC 9113 section 8.5), so a finished response does not stop the request.
    var tunnel = Owed.No
    var resetCode: H2Code = H2Code.NoError
    var receiveWindow = 0L
    var consumed = 0L
    var flow = UploadFlow()
    var expected = BodyBound.None
    var received = 0L

    // Whether the handler the call layer started for this stream has returned ([H2Server.handlerReturned]).
    var handler = Handler.Running

    // The stream is over but its handler is not (with [ResetAccounting.UntilHandlerReturns]): the place stays taken and answers no frame.
    var retired = Owed.No

    // When the response began to wait for a window of a useful size, on the connection's clock; [NOT_STALLED] when it does not.
    var heldAt = NOT_STALLED
}

/** Where an [UploadFlow]'s released octets go for the connection: credited as released, or already given back. */
internal enum class ConnCredit { OnRelease, Returned }

/** The [Flow] of a request's content, whose octets count against the connection's window until they are released ([H2Link.connConsumed]). */
internal class UploadFlow : Flow() {
    var connection = ConnCredit.OnRelease

    // Lane: gives back to the connection, once, every octet still held or released and not taken; later releases
    // only count down [held].
    fun returnAll(): Long {
        if (connection == ConnCredit.Returned) return 0
        connection = ConnCredit.Returned
        // Handed up and not yet credited: released and untaken, or still held.
        val owed = held
        held -= credit.take().inWholeBytes
        return owed
    }
}

/** Whether the call layer's handler of one stream has returned. */
internal enum class Handler { Running, Returned }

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

/** The answer to a request whose head was over the list size (RFC 9113 §10.5.1): no field, no content. */
internal object TooLarge {
    val head: ResponseHead = ResponseHead(Status.RequestHeaderFieldsTooLarge, HttpVersion.Http2, Fields.Empty)
}
