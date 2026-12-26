package com.ditchoom.http.okhttp

import com.ditchoom.http.BadUrl
import com.ditchoom.http.LengthMismatch
import com.ditchoom.http.Silent
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.Untrusted
import okhttp3.HttpUrl
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * A call that the HTTP client could not answer, as OkHttp's callers know one: an [IOException]. The exceptions an app catches
 * ([java.net.SocketTimeoutException], [java.net.UnknownHostException], [java.net.ConnectException],
 * [javax.net.ssl.SSLHandshakeException], [javax.net.ssl.SSLPeerUnverifiedException]...) carry one of these as their `cause`; where
 * OkHttp's world has no class for the failure, this is what is thrown itself. [failure] is the typed value: branch on it for what no
 * exception class says.
 *
 * ```kotlin given="call: okhttp3.Call"
 * try {
 *     call.execute().use { println(it.code) }
 * } catch (e: java.net.SocketTimeoutException) {
 *     val why = (e.cause as? HttpCallFailure)?.failure     // Silent(...), or a transport timeout
 *     println("gave up: $why")
 * }
 * ```
 */
public sealed class HttpCallFailure(
    /** The failure the HTTP client answered with. */
    public val failure: Failure,
) : IOException(failure.toString()) {
    /** The request never left (or the server said it did not act on it): sending it again is safe, whatever the method. */
    public class NotSent internal constructor(
        failure: Failure,
    ) : HttpCallFailure(failure)

    /** The request left and no usable response came: the server may have acted on it, so sending it again may do it twice. */
    public class NoResponse internal constructor(
        failure: Failure,
    ) : HttpCallFailure(failure)
}

/** The exception for the failure [why] of a call whose request [sent] or not: the OkHttp class that says it, with [HttpCallFailure] as its cause. */
internal fun ioFailure(
    why: Failure,
    sent: Sent,
): IOException {
    val own = if (sent == Sent.Never) HttpCallFailure.NotSent(why) else HttpCallFailure.NoResponse(why)
    return when (why) {
        is Unreachable -> transport(why.why, own)
        is Untrusted -> trust(why.why, own)
        is Silent -> SocketTimeoutException("timeout").apply { initCause(own) }
        is LengthMismatch -> ProtocolException("expected ${why.declared} bytes but received ${why.sent}").apply { initCause(own) }
        is BadUrl -> IOException("Unexpected URL", own)
        is End -> end(why, own)
        else -> own
    }
}

/**
 * The exception for a request that left and has no answer. A connection that just ended is what OkHttp's callers know as this text and class: an
 * [IOException] that a retry may be made for, not the [ProtocolException] of a server that broke the rules.
 */
internal fun noAnswer(
    why: Failure,
    url: HttpUrl,
): IOException =
    when (why) {
        End.PeerFinished, is End.PeerClosed, is End.Truncated -> {
            val ended = EOFException("the connection ended before the answer").apply { initCause(HttpCallFailure.NoResponse(why)) }
            IOException("unexpected end of stream on ${url.redact()}", ended)
        }
        else -> ioFailure(why, Sent.Maybe)
    }

/** The exception for a content that ended [end] before its last byte: what a read of a cut response throws. */
internal fun endedEarly(end: End): IOException = end(end, HttpCallFailure.NoResponse(end))

private fun end(
    end: End,
    own: HttpCallFailure,
): IOException =
    when (end) {
        End.PeerFinished, is End.Truncated -> ProtocolException("unexpected end of stream").apply { initCause(own) }
        is End.PeerClosed -> EOFException("stream closed by the server").apply { initCause(own) }
        is End.PeerReset -> SocketException("Connection reset").apply { initCause(own) }
        End.WeFinished, is End.WeClosed, is End.WeReset -> IOException("Canceled", own)
        is End.Lost ->
            if (end.why == LossKind.CallSilent ||
                end.why == LossKind.IdleTimeout
            ) {
                timeout(own)
            } else {
                SocketException("Connection reset").apply { initCause(own) }
            }
        is End.Violated, is End.Overrun -> ProtocolException(end.toString()).apply { initCause(own) }
        is End.Threw -> IOException(end.cause)
    }

private fun timeout(own: HttpCallFailure): IOException = SocketTimeoutException("timeout").apply { initCause(own) }

private fun transport(
    why: TransportFailure,
    own: HttpCallFailure,
): IOException =
    when (why) {
        is TransportFailure.UnknownHost -> UnknownHostException(why.name.ascii).apply { initCause(own) }
        is TransportFailure.Timeout -> timeout(own)
        is TransportFailure.Connect ->
            when (why) {
                is TransportFailure.Connect.OsTimedOut -> timeout(own)
                is TransportFailure.Connect.HostUnreachable -> NoRouteToHostException(why.description).apply { initCause(own) }
                is TransportFailure.Connect.HandshakeClosedByPeer, is TransportFailure.Connect.HandshakeClosedByPeerApplication ->
                    SSLHandshakeException(why.description).apply { initCause(own) }
                else -> ConnectException(why.description).apply { initCause(own) }
            }
        is TransportFailure.Closed ->
            when (why) {
                TransportFailure.Closed.EndOfStream -> EOFException(why.description).apply { initCause(own) }
                else -> SocketException(why.description).apply { initCause(own) }
            }
        is TransportFailure.Tls -> tls(why, own)
        is TransportFailure.Listen, is TransportFailure.Resource, is TransportFailure.Io -> IOException(why.description, own)
    }

/** A certificate that names the wrong host, or a pin that did not match, is a peer that cannot be verified; every other refusal is a handshake that failed. */
private fun tls(
    why: TransportFailure.Tls,
    own: HttpCallFailure,
): IOException =
    when (why) {
        is TransportFailure.Tls.CertificateHashPinning -> SSLPeerUnverifiedException(why.description).apply { initCause(own) }
        is TransportFailure.Tls.ServerCertificateRejected ->
            if (namesWrongHost(
                    why.rejection,
                )
            ) {
                unverified(why.description, own)
            } else {
                SSLHandshakeException(why.description).apply { initCause(own) }
            }
        else -> SSLHandshakeException(why.description).apply { initCause(own) }
    }

private fun trust(
    why: TrustFailure,
    own: HttpCallFailure,
): IOException =
    when (why) {
        is TrustFailure.Pin -> SSLPeerUnverifiedException(why.toString()).apply { initCause(own) }
        is TrustFailure.Chain ->
            if (namesWrongHost(why.rejection)) {
                unverified(why.rejection.description, own)
            } else {
                SSLHandshakeException(why.rejection.description).apply { initCause(own) }
            }
        is TrustFailure.Alerted -> SSLHandshakeException(why.toString()).apply { initCause(own) }
    }

private fun unverified(
    text: String,
    own: HttpCallFailure,
): SSLException = SSLPeerUnverifiedException(text).apply { initCause(own) }

private fun namesWrongHost(rejection: PeerCertificateRejection): Boolean =
    when (rejection) {
        is PeerCertificateRejection.ChainNotVerified -> rejection.verdict.fault == ChainFault.NameMismatch
        is PeerCertificateRejection.UntrustedBySystem -> false
        else -> false
    }

/** A thrown [InterruptedIOException] is OkHttp's own word for a call that ran out of time: `timeout`. */
internal fun timedOut(): IOException = InterruptedIOException("timeout")

/** Whether a request left: what the HTTP client's `NotSent` and `NoResponse` answers say. */
internal enum class Sent { Never, Maybe }
