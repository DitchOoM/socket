@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h2.server

import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldNotAllowed
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.RequestHead
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.StatusNotAllowedHere
import com.ditchoom.http.h2.ConnectionSpecificField
import com.ditchoom.http.h2.H2Answer
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2Server
import com.ditchoom.http.h2.H2Stream
import com.ditchoom.http.h2.RequestKind
import com.ditchoom.http.serving.HeadAnswer
import com.ditchoom.http.serving.RespondAsk
import com.ditchoom.http.serving.ServingLane
import com.ditchoom.http.serving.lengthRefused
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.sansio.Fields

/** One request stream of an HTTP/2 server: the [ServingLane] of every version, on [H2Server]. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class ServerLane(
    served: ServedCore,
    val id: H2Stream,
    head: RequestHead,
    val kind: RequestKind,
) : ServingLane<H2Server, H2Code>(served, head, H2_FRAME_BYTES) {
    init {
        // Of a stream's silence the machine knows nothing: the other streams go on. So the handler's own read ends it.
        pipe.readGap =
            served.options.shared.waits.content
                .toDuration()
    }

    override val number: Long get() = id.id.toLong()

    override val cancelCode: H2Code get() = H2Code.Cancel

    override val internalErrorCode: H2Code get() = H2Code.InternalError

    override fun handlerReturnedOn(server: H2Server) = server.handlerReturned(id)

    override fun cutOn(
        server: H2Server,
        code: H2Code,
    ) = server.reset(id, code)

    // Its own stream is reset (RFC 9113 section 5.4.2), never the connection.
    override fun handlerThrewOn(
        server: H2Server,
        cause: Throwable,
    ) = server.handlerThrew(id, cause)

    override fun respondOn(
        server: H2Server,
        ask: RespondAsk.Head,
    ): HeadAnswer = given(ask.head) { server.respond(id, ask.head, ask.content) }

    override fun interimOn(
        server: H2Server,
        with: ResponseHead,
    ): HeadAnswer = given(with) { server.interim(id, with) }

    override fun continueOn(server: H2Server): HeadAnswer =
        interimOn(server, ResponseHead(Status.Continue, HttpVersion.Http2, Fields.Empty))

    private inline fun given(
        head: ResponseHead,
        give: () -> H2Answer,
    ): HeadAnswer =
        try {
            when (give()) {
                H2Answer.Taken -> HeadAnswer.Taken
                H2Answer.StreamGone -> HeadAnswer.Gone
                H2Answer.Closed -> HeadAnswer.Closed
                H2Answer.Busy -> HeadAnswer.Busy
                H2Answer.WrongStatus -> HeadAnswer.Refused(StatusNotAllowedHere(head.status))
            }
        } catch (e: ConnectionSpecificField) {
            HeadAnswer.Refused(FieldNotAllowed(e.name))
        } catch (e: ContentLengthMismatch) {
            HeadAnswer.Refused(lengthRefused(e))
        }

    private companion object {
        /** RFC 9113 section 4.2: no peer asks for less than this, so a piece of this size is never split by a frame. */
        const val H2_FRAME_BYTES = 16384
    }
}
