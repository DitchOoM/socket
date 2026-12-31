package com.ditchoom.http

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.Evidenced
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.Value
import com.ditchoom.outcome.describe
import com.ditchoom.outcome.retry
import com.ditchoom.sansio.FieldName
import kotlin.time.Duration

/**
 * Why an HTTP call has no answer that is a success, where it is HTTP that says so. What to do about it is its [kind]. A call whose
 * connection ended under it fails with that connection's [com.ditchoom.outcome.End] itself, and one whose dial failed with what the
 * transport said.
 */
@ExperimentalHttpApi
@OptIn(ProtocolAuthor::class)
public sealed interface HttpFailure : Failure

/**
 * The peer did not act on the request, and may have said so with [code] (HTTP/2 or HTTP/3 GOAWAY past it,
 * REFUSED_STREAM); [EndCode.None] for an HTTP/1.1 connection that closed before the request went out. Safe to send
 * again, whatever the method.
 */
@ExperimentalHttpApi
public class NotProcessed(
    public val code: EndCode,
) : HttpFailure,
    RequestNotSent {
    override val kind: FailureKind get() = code.kind

    override fun toString(): String = "Failure/Http/NotProcessed(code=${code.describe()})"
}

/** Which wait of a call went silent: for the response head, for the next piece of the response content, or for the server to take more of the request content. */
@ExperimentalHttpApi
public sealed interface SilentWait {
    /** Nothing of the response, not even an interim head, after the whole request was out. */
    public object Head : SilentWait {
        override fun toString(): String = "Head"
    }

    /** No piece of the response content for the call's silence limit. */
    public object Content : SilentWait {
        override fun toString(): String = "Content"
    }

    /** The server took no more of the request content for the call's silence limit. */
    public object Upload : SilentWait {
        override fun toString(): String = "Upload"
    }

    /** The server stopped taking the request content, with [code] (HTTP/3's STOP_SENDING), and then said nothing of the response. */
    @Value
    public class HeadAfterStop(
        public val code: EndCode,
    ) : SilentWait {
        override fun toString(): String = "HeadAfterStop(code=${code.describe()})"
    }
}

/**
 * The call moved no byte for [limit] while it waited ([wait]): the client gave up on it (`Silence`). The request has left, so the server may
 * have acted on it, and a client never sends it again by itself.
 */
@ExperimentalHttpApi
public class Silent(
    public val wait: SilentWait,
    public val limit: Duration,
) : HttpFailure,
    ResponseLost.NoAnswer {
    override val kind: FailureKind get() = FailureKind.tooSlow

    override fun toString(): String = "Failure/Http/Silent(wait=$wait, limit=$limit)"
}

/**
 * The server answered [status], one that asks to try later (408, 425, 429, 502, 503, 504; [Status.asksLater]), with
 * [hint] when it said how much later. [evidence] is the response's body, as far as the client's evidence limits keep it.
 */
@ExperimentalHttpApi
public class AnsweredLater(
    public val status: Status,
    public val hint: RetryHint,
    override val evidence: Evidence,
) : HttpFailure,
    ResponseLost.TurnedAway,
    Evidenced {
    override val kind: FailureKind get() = status.failureKind(hint)

    override fun toString(): String = "Failure/Http/AnsweredLater(status=$status, hint=$hint, body=$evidence)"
}

/** When a server that asked to try later said to (`Retry-After`, RFC 9110 section 10.2.3). */
@ExperimentalHttpApi
public sealed interface RetryHint {
    /** It did not say, or named a date. */
    public object Unstated : RetryHint {
        override fun toString(): String = "Unstated"
    }

    /** Not before [delay] has passed since the response. */
    public class After(
        public val delay: Duration,
    ) : RetryHint {
        override fun toString(): String = "After($delay)"
    }
}

/**
 * The server answered [status], neither a success nor one that asks to try later. [evidence] is the response's body, as
 * far as the client's evidence limits keep it.
 */
@ExperimentalHttpApi
public class AnsweredNo(
    public val status: Status,
    override val evidence: Evidence,
) : HttpFailure,
    ResponseLost.TurnedAway,
    Evidenced {
    override val kind: FailureKind get() = status.failureKind(RetryHint.Unstated)

    override fun toString(): String = "Failure/Http/AnsweredNo(status=$status, body=$evidence)"
}

/** The request's head is larger than [which] allows: [asked] where [allowed] is the bound. */
@ExperimentalHttpApi
public class HeadTooLarge(
    public val which: Limit,
    public val asked: Long,
    public val allowed: Long,
) : HttpFailure,
    RequestNotSent.BadCall,
    ResponseLost.NotUnderstood {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Http/HeadTooLarge(which=$which, asked=$asked, allowed=$allowed)"
}

/** Why a response's content cannot be the call's value: no decoder can read it, or it is more than the client holds for one. [evidence] is its start. */
@ExperimentalHttpApi
public sealed interface ContentUnreadable :
    HttpFailure,
    ResponseLost.NotUnderstood,
    Evidenced

/**
 * The response's content passed [allowed] bytes, the most the client holds for a decoder (`HttpSettings.maxContentBytes`): it stopped reading
 * there. A block (`http.get(url) { }`) reads content of any size. Not the server's 413.
 */
@ExperimentalHttpApi
@Value
public class ResponseTooLarge(
    public val allowed: ByteCount,
    override val evidence: Evidence,
) : ContentUnreadable {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Http/ResponseTooLarge(allowed=$allowed, content=$evidence)"
}

/**
 * The content came, and it cannot be made the call's value: [cause] is what was thrown over it. [evidence] is the content, as far as the
 * client's evidence limits keep it. Which of the two it is says whether another try can help.
 */
@ExperimentalHttpApi
public sealed interface Undecodable : ContentUnreadable {
    public val cause: Throwable

    /**
     * The content came compressed and does not unpack: it is damaged, cut, or followed by bytes that are no part of it. Another try can
     * help when it was damaged on its way. [cause] is buffer-compression's `CompressionException`. Content that came unpacked and was
     * damaged is not known to be: it is what its decoder makes of it.
     */
    public class Corrupt(
        override val cause: Throwable,
        override val evidence: Evidence,
    ) : Undecodable {
        override val kind: FailureKind get() = FailureKind.peerBroken

        // The same cause (the exception object) and the same kept bytes: for a test of an application.
        override fun equals(other: Any?): Boolean = other is Corrupt && other.cause == cause && other.evidence == evidence

        override fun hashCode(): Int = cause.hashCode() * 31 + evidence.hashCode()

        override fun toString(): String = "Failure/Http/Undecodable/Corrupt(cause=${cause::class.simpleName}, content=$evidence)"
    }

    /**
     * The content is not the call's type: its decoder refused it, and [cause] is what the decoder threw (a kotlinx-serialization
     * `SerializationException`, a codec's `DecodeException`, ...). The same answer is refused again. A decoder that failed in any other way
     * is a bug, `End.Threw`, never this.
     */
    public class WrongFormat(
        override val cause: Throwable,
        override val evidence: Evidence,
    ) : Undecodable {
        override val kind: FailureKind get() = FailureKind.peerBroken

        // The same cause (the exception object) and the same kept bytes: for a test of an application.
        override fun equals(other: Any?): Boolean = other is WrongFormat && other.cause == cause && other.evidence == evidence

        override fun hashCode(): Int = cause.hashCode() * 31 + evidence.hashCode()

        override fun toString(): String = "Failure/Http/Undecodable/WrongFormat(cause=${cause::class.simpleName}, content=$evidence)"
    }
}

/**
 * The text a caller gave for a URL is no `http` or `https` URL, for [problem]: nothing was sent. The text is not kept: it may hold a
 * credential or a token in its query, and a failure is logged.
 */
@ExperimentalHttpApi
public class BadUrl(
    public val problem: UrlProblem,
) : HttpFailure,
    RequestNotSent.BadCall {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun equals(other: Any?): Boolean = other is BadUrl && other.problem == problem

    override fun hashCode(): Int = problem.hashCode()

    override fun toString(): String = "Failure/Http/BadUrl(problem=$problem)"
}

/**
 * The codec the client was given has no way to read or write the type named [type]: found before the request was built, so nothing
 * was sent. A body codec answers it when its serializer for the type cannot be made (`kotlinx-serialization`: no serializer).
 */
@ExperimentalHttpApi
public class NoCodecFor(
    public val type: String,
) : HttpFailure,
    RequestNotSent.BadCall {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun equals(other: Any?): Boolean = other is NoCodecFor && other.type == type

    override fun hashCode(): Int = type.hashCode()

    override fun toString(): String = "Failure/Http/NoCodecFor(type=$type)"
}

/** Neither HTTP/3 nor TCP reached the origin: [http3] and [tcp] say why each did not. Nothing of the request was sent. */
@ExperimentalHttpApi
public class NeitherConnected(
    public val http3: RequestNotSent,
    public val tcp: RequestNotSent,
) : HttpFailure,
    RequestNotSent {
    /** TCP's, the way that most networks let through, unless only HTTP/3's gives hope. */
    override val kind: FailureKind
        get() = if (tcp.kind.retry === Retry.NotAsIs && http3.kind.retry !== Retry.NotAsIs) http3.kind else tcp.kind

    override fun toString(): String = "Failure/Http/NeitherConnected(http3=$http3, tcp=$tcp)"
}

/** The server sent more than [limit] interim heads (1xx) for one request and no final one: the client ended the wait. */
@ExperimentalHttpApi
public class TooManyInterimHeads(
    public val limit: Int,
) : HttpFailure,
    ResponseLost.NotUnderstood {
    override val kind: FailureKind get() = FailureKind.peerBroken

    override fun toString(): String = "Failure/Http/TooManyInterimHeads(limit=$limit)"
}

/** The connection's version cannot carry the request (a trailer to an HTTP/1.0 peer, CONNECT-UDP over HTTP/1.1). */
@ExperimentalHttpApi
public class Unsupported(
    public val version: HttpVersion,
) : HttpFailure,
    RequestNotSent.BadCall,
    TrailersNotSent {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Http/Unsupported(version=$version)"
}

/** The server does not speak [version], and the call may use no other: nothing of the request was sent. */
@ExperimentalHttpApi
public class VersionNotSpoken(
    public val version: HttpVersion,
) : HttpFailure,
    RequestNotSent.BadCall {
    override val kind: FailureKind get() = FailureKind.declined

    override fun toString(): String = "Failure/Http/VersionNotSpoken(version=$version)"
}

/**
 * What the client's settings ask of the origin's TLS, [asked], is not possible on this way to it: nothing was sent, and the client never
 * connects with a weaker check, or without the certificate, instead. As [NeitherConnected.http3] it says why HTTP/3 was not used.
 */
@ExperimentalHttpApi
public class TlsNotPossible(
    public val asked: TlsDemand,
) : HttpFailure,
    RequestNotSent.BadCall {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Http/TlsNotPossible(asked=$asked)"
}

/** What an origin's TLS settings ask that only some HTTP versions can do ([TlsNotPossible]). */
@ExperimentalHttpApi
public sealed interface TlsDemand {
    /** A client certificate (`TlsConfig.withClientIdentity`). A connection of HTTP/3 shows none, so the origin is reached over TCP alone. */
    public object ClientCertificate : TlsDemand {
        override fun toString(): String = "ClientCertificate"
    }

    /**
     * Roots of the app's own, a pin or a verifier in the TLS settings of the origin. HTTP/3 does not take them from there yet, so the origin is
     * reached over TCP alone.
     */
    public object ServerCheck : TlsDemand {
        override fun toString(): String = "ServerCheck"
    }

    /**
     * A checked chain with any name (`HostnameCheck.Skipped`). HTTP/3 checks the name whenever it checks the chain, so the origin is reached
     * over TCP alone.
     */
    public object AnyName : TlsDemand {
        override fun toString(): String = "AnyName"
    }

    /** A check that HTTP/3 alone can make (`HttpSettings.withHttp3Check`), so the origin is never reached over TCP. */
    public object Http3Check : TlsDemand {
        override fun toString(): String = "Http3Check"
    }
}

/** The request carries the field [name], which its version cannot carry (a connection-specific field in HTTP/2 or HTTP/3, a pseudo-field in trailers). */
@ExperimentalHttpApi
public class FieldNotAllowed(
    public val name: FieldName,
) : HttpFailure,
    RequestNotSent.BadCall,
    TrailersNotSent,
    InterimNotSent {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Http/FieldNotAllowed(name=${name.text})"
}

/**
 * The HTTP/2 server did not enable the extended CONNECT method: its SETTINGS carried no SETTINGS_ENABLE_CONNECT_PROTOCOL of 1 (RFC 8441
 * section 3), so a client must not use it. Nothing was sent for the tunnel; another version or connection may do it.
 */
@ExperimentalHttpApi
public object ExtendedConnectNotEnabled :
    HttpFailure,
    RequestNotSent.BadCall {
    override val kind: FailureKind get() = FailureKind.declined

    override fun toString(): String = "Failure/Http/ExtendedConnectNotEnabled"
}

/**
 * A response was given with a status of the wrong class for the call: a final answer takes 200 to 599, an interim head 100 to 199
 * but 101 (switching protocols is not an interim head), and none once the final answer began. Nothing was sent.
 */
@ExperimentalHttpApi
public class StatusNotAllowedHere(
    public val status: Status,
) : HttpFailure,
    InterimNotSent,
    ResponseLost.NotUnderstood {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Http/StatusNotAllowedHere(status=$status)"
}

/** The request's Content-Length is not a count, or its values disagree, so there is no length to hold its content to. Nothing was sent. */
@ExperimentalHttpApi
public object UnreadableContentLength :
    HttpFailure,
    RequestNotSent.BadCall,
    ResponseLost.NotUnderstood {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Http/UnreadableContentLength"
}
