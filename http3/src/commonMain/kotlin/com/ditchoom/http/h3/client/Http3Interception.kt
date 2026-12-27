@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.http.Method
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.Http3TransportFailure
import com.ditchoom.http.h3.webtransport.WebTransportConnect
import com.ditchoom.http.h3.webtransport.WebTransportRefusal
import com.ditchoom.http.h3.webtransport.kind
import com.ditchoom.http.nameIs
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Repeat
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OpenAttempt
import com.ditchoom.transport.Releases

/**
 * An interceptor of the connection's config ([com.ditchoom.transport.TransportConfig.withInterceptor]) answered a request with
 * [failure] of its own: nothing the request did, so it says nothing of what was sent.
 */
class Http3RequestIntercepted(
    val failure: Failure,
) : Exception(failure.toString())

/** What a request came to, before an interceptor saw it: the response, or the exception that sending it threw. */
internal sealed interface RequestAnswer {
    class Sent(
        val response: Http3Response,
    ) : RequestAnswer

    class Threw(
        val error: Exception,
    ) : RequestAnswer
}

/**
 * One request as the config's interceptors wrap it: `send` is the request itself, once. The exceptions a failed request throws
 * ([Http3TransportException], [Http3StreamException]) are an [End.Threw] to an interceptor and come back as the very
 * exception when no interceptor answered otherwise; a failure an interceptor answered of its own is thrown as
 * [Http3RequestIntercepted]. A body that is a buffer is read from where it started on each attempt.
 */
internal abstract class RequestOpen(
    closing: Releases,
    private val body: RequestBody,
) : OpenAttempt<RequestAnswer, Http3Response>(closing) {
    private val bodyStart =
        when (body) {
            RequestBody.None -> 0
            is RequestBody.Bytes -> body.content.position()
        }

    protected abstract suspend fun send(): Http3Response

    override suspend fun open(): RequestAnswer {
        if (body is RequestBody.Bytes) body.content.position(bodyStart)
        return try {
            RequestAnswer.Sent(send())
        } catch (e: Http3TransportException) {
            RequestAnswer.Threw(e)
        } catch (e: Http3StreamException) {
            RequestAnswer.Threw(e)
        }
    }

    override fun split(answer: RequestAnswer): CallResult<Http3Response> =
        when (answer) {
            is RequestAnswer.Sent -> CallResult.ok(answer.response)
            is RequestAnswer.Threw -> CallResult.failed(End.Threw(answer.error))
        }

    override fun join(value: Http3Response): RequestAnswer = RequestAnswer.Sent(value)

    /** The rest of the response is not wanted: the server is told to stop sending it. */
    override suspend fun release(value: Http3Response) = value.cancel()

    override fun foreign(failure: Failure): RequestAnswer = RequestAnswer.Threw(Http3RequestIntercepted(failure))

    /**
     * A request that never left (the stream limit held its open past the deadline) may be sent again; one whose response did not
     * come in time may be, if it is replay-safe; the rest are not repeated.
     */
    override fun repeat(why: Failure): Repeat {
        val thrown = (why as? End.Threw)?.cause as? Http3TransportException ?: return Repeat.Never
        return when (thrown.failure) {
            Http3TransportFailure.NotNow.OpenDeadlinePassed -> Repeat.Always
            is Http3TransportFailure.NotNow.ReadDeadlinePassed -> Repeat.WhenSafe
            else -> Repeat.Never
        }
    }

    /** The response, or the exception, [answer] is. */
    fun unwrap(answer: RequestAnswer): Http3Response =
        when (answer) {
            is RequestAnswer.Sent -> answer.response
            is RequestAnswer.Threw -> throw answer.error
        }
}

/** Whether repeating a request of [method] with [fields] has the effect of sending it once. */
internal fun replaySafety(
    method: Method,
    fields: Fields,
): ReplaySafety =
    if (method == Method.Get || method == Method.Head || method == Method.Options || fields.has(IDEMPOTENCY_KEY)) {
        ReplaySafety.Safe
    } else {
        ReplaySafety.Unsafe
    }

private val IDEMPOTENCY_KEY = FieldName("idempotency-key")

private fun Fields.has(name: FieldName): Boolean {
    for (i in 0 until size) if (nameIs(i, name)) return true
    return false
}

/** A session that [WebTransportConnect.NotEstablished] made none of, as an interceptor sees it. */
@OptIn(ProtocolAuthor::class)
internal class NoSessionMade(
    val answer: WebTransportConnect.NotEstablished,
) : Failure {
    override val kind: FailureKind get() = answer.kind

    override fun toString(): String = "Failure/WebTransport/NotEstablished($answer)"
}

/**
 * One session open as the config's interceptors wrap it: a CONNECT that made no session is repeated when nothing it said rules that out.
 * [close] ends a session they do not answer, and is nothing for a block's value, whose session has ended.
 */
internal class SessionOpen<R>(
    closing: Releases,
    private val close: suspend (R) -> Unit,
    private val connect: suspend () -> WebTransportConnect<R>,
) : OpenAttempt<WebTransportConnect<R>, WebTransportConnect.Established<R>>(closing) {
    override suspend fun open(): WebTransportConnect<R> = connect()

    override fun split(answer: WebTransportConnect<R>): CallResult<WebTransportConnect.Established<R>> =
        when (answer) {
            is WebTransportConnect.Established -> CallResult.ok(answer)
            is WebTransportConnect.NotEstablished -> CallResult.failed(NoSessionMade(answer))
        }

    override fun join(value: WebTransportConnect.Established<R>): WebTransportConnect<R> = value

    override suspend fun release(value: WebTransportConnect.Established<R>) = close(value.value)

    override fun foreign(failure: Failure): WebTransportConnect<R> = WebTransportConnect.Intercepted(failure)

    /** Nothing was sent for a limit or a settings wait that ran out: again. A CONNECT the server did not take is no session, so again if safe. */
    override fun repeat(why: Failure): Repeat {
        val answer = (why as? NoSessionMade)?.answer ?: return Repeat.Never
        return when (answer) {
            is WebTransportConnect.Refused ->
                when (answer.refusal) {
                    is WebTransportRefusal.SessionLimit, WebTransportRefusal.SettingsDeadlinePassed -> Repeat.Always
                    else -> Repeat.Never
                }
            is WebTransportConnect.Failed -> Repeat.WhenSafe
            is WebTransportConnect.Intercepted -> Repeat.Never
        }
    }
}
