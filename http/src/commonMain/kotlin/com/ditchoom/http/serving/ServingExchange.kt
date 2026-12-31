@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.http.InternalHttpApi::class)
@file:MustUseReturnValues

package com.ditchoom.http.serving

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InterimNotSent
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.StatusNotAllowedHere
import com.ditchoom.http.server.ContentClip
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.http.server.ServerRequest
import com.ditchoom.http.server.ServerResponseBody
import com.ditchoom.http.server.headWithLength
import com.ditchoom.http.server.noContentFor
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.io.write
import com.ditchoom.outcome.Outcome

/** The exchange a handler is called with, whatever the HTTP version: the lane's request and the answer's verbs. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal abstract class ServingExchange(
    private val served: ServingLane<*, *>,
) : ServerExchange {
    final override val request: ServerRequest = ServedRequest(served)

    override suspend fun respond(
        head: ResponseHead,
        body: @IoDsl suspend ServerResponseBody.() -> Unit,
    ): Responded = respond(head, RespondAsk.LENGTH_UNKNOWN, body)

    /** [length]: how many bytes [body] writes when the caller knows, for a version whose head says it. */
    private suspend inline fun respond(
        head: ResponseHead,
        length: Long,
        body: suspend ServerResponseBody.() -> Unit,
    ): Responded {
        if (!served.answer(head, served, length)) return Responded.AlreadyAnswered(served.responded.await())
        val content = ResponseBodyHandle(served, ContentClip.of(served.head.method, head))
        content.body()
        // The block's return ends the response; a block that closed it itself changes nothing.
        content.closeWrite().let { }
        return served.responded.await()
    }

    override suspend fun respond(
        head: ResponseHead,
        content: ReadBuffer,
    ): Responded {
        val size = content.remaining()
        when (ContentClip.of(served.head.method, head)) {
            // Nothing is written and the answer is not used up: the handler may answer again.
            ContentClip.Refuse -> if (size > 0) return Responded.NotSent(noContentFor(size.toLong()))
            // The head it would have for GET, with the length when it is known; the content is not read and stays the caller's.
            ContentClip.Drop -> {
                val sent = headWithLength(head, size.toLong(), served.core.memory)
                try {
                    return respond(sent.head)
                } finally {
                    sent.release()
                }
            }
            ContentClip.Pass -> Unit
        }
        return respond(head, size.toLong()) {
            if (size > 0) write(content).let { }
        }
    }

    override suspend fun respond(head: ResponseHead): Responded {
        if (!served.answer(head, MessageContent.None)) return Responded.AlreadyAnswered(served.responded.await())
        return served.responded.await()
    }

    override suspend fun interim(head: ResponseHead): Outcome<Unit, InterimNotSent> {
        // 100 Continue is the connection's own (sent when the content is first read).
        if (head.status == Status.Continue) return Outcome.failed(StatusNotAllowedHere(head.status))
        return served.interim(head)
    }
}
