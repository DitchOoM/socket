@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.Http3TransportFailure
import com.ditchoom.http.h3.webtransport.Http3WebTransportSession
import com.ditchoom.http.nameIs
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Repeat
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.transport.Intercepted
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OpenAttempt
import com.ditchoom.transport.Releases
import com.ditchoom.webtransport.SessionNotOpened

/**
 * An interceptor of the connection's config ([com.ditchoom.transport.TransportConfig.withInterceptor]) answered a request with
 * [failure] of its own: nothing the request did, so it says nothing of what was sent.
 */
@ExperimentalHttpApi
public class Http3RequestIntercepted(
    public val failure: Failure,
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
    private val body: Http3Content,
) : OpenAttempt<RequestAnswer, Http3Response>(closing) {
    private val bodyStart =
        when (body) {
            Http3Content.None -> 0
            is Http3Content.Bytes -> body.content.position()
        }

    protected abstract suspend fun send(): Http3Response

    override suspend fun open(): RequestAnswer {
        if (body is Http3Content.Bytes) body.content.position(bodyStart)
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

/**
 * One session open as the config's interceptors wrap it: a CONNECT that made no session is repeated when nothing it said rules that out.
 * A session they do not answer is closed.
 */
internal class SessionOpen(
    closing: Releases,
    private val connect: suspend () -> Outcome<Http3WebTransportSession, SessionNotOpened>,
) : OpenAttempt<Outcome<Http3WebTransportSession, SessionNotOpened>, Http3WebTransportSession>(closing) {
    override suspend fun open(): Outcome<Http3WebTransportSession, SessionNotOpened> = connect()

    override fun split(answer: Outcome<Http3WebTransportSession, SessionNotOpened>): CallResult<Http3WebTransportSession> =
        answer.fold({ CallResult.ok(it) }, { CallResult.failed(it) })

    override fun join(value: Http3WebTransportSession): Outcome<Http3WebTransportSession, SessionNotOpened> = Outcome.ok(value)

    override suspend fun release(value: Http3WebTransportSession) = value.core.closeNow().let { }

    /** What an interceptor of the app ended the call with: a failure of ours stays as it is, the app's own is an open it stopped. */
    override fun foreign(failure: Failure): Outcome<Http3WebTransportSession, SessionNotOpened> =
        Outcome.failed(if (failure is SessionNotOpened) failure else SessionNotOpened.NoConnection(Intercepted(failure)))

    /** Nothing was sent for a limit or a settings wait that ran out: again. A CONNECT the server did not take is no session, so again if safe. */
    override fun repeat(why: Failure): Repeat {
        // What an interceptor of the app ended the call with was no CONNECT's answer: not again.
        if (why !is SessionNotOpened) return Repeat.Never
        return when (val reason: SessionNotOpened = why) {
            is SessionNotOpened.CannotWebTransport -> repeatCannot(reason)
            is SessionNotOpened.Refused -> Repeat.WhenSafe
            // A connection's end is never a reset (QuicConnectionEnd.asEnd): a reset is the server's answer to this CONNECT's own stream.
            is SessionNotOpened.Ended -> if (reason.end is End.PeerReset) Repeat.WhenSafe else Repeat.Never
            // Another try on this connection is told the same: it is over or going away, or the two ends do not agree.
            is SessionNotOpened.NoConnection, is SessionNotOpened.BadSetup -> Repeat.Never
            is SessionNotOpened.NotKnown -> repeatNotKnown(reason)
        }
    }

    private fun repeatCannot(reason: SessionNotOpened.CannotWebTransport): Repeat =
        when (reason) {
            is SessionNotOpened.CannotWebTransport.SessionLimitReached,
            SessionNotOpened.CannotWebTransport.SettingsDeadlinePassed,
            -> Repeat.Always
            is SessionNotOpened.CannotWebTransport.PeerSessionLimit,
            SessionNotOpened.CannotWebTransport.ConnectDeadlinePassed,
            -> Repeat.WhenSafe
            is SessionNotOpened.CannotWebTransport.PeerDoesNotSupport,
            SessionNotOpened.CannotWebTransport.ConnectionGoingAway,
            -> Repeat.Never
            // A case a later version adds is told the same as a peer that cannot: not again.
            else -> Repeat.Never
        }

    private fun repeatNotKnown(reason: SessionNotOpened.NotKnown): Repeat =
        when (reason) {
            is SessionNotOpened.NotKnown.ProtocolMismatch, is SessionNotOpened.NotKnown.MalformedConnectResponse -> Repeat.WhenSafe
            is SessionNotOpened.NotKnown.PlatformFailed, is SessionNotOpened.NotKnown.Unnamed -> Repeat.Never
            else -> Repeat.Never
        }
}
