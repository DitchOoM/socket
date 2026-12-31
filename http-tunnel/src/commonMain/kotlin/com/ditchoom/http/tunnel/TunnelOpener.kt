package com.ditchoom.http.tunnel

import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Scheme
import com.ditchoom.io.BidiStream
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Fields

/**
 * Opens byte tunnels over HTTP: one interface for what HTTP/1.1 does with `Upgrade` and `CONNECT` (RFC 9110 section 7.8 and
 * 9.3.6) and what HTTP/2 does with the extended CONNECT method (RFC 8441). What runs inside the tunnel (a WebSocket, a proxied
 * TLS connection) is the caller's; the opener only gets the tunnel open and says why it could not.
 *
 * ```
 * when (val open = tunnels.open(TunnelRequest.Upgrade(Authority("example.com"), RequestTarget("/chat"), ProtocolName.WebSocket))) {
 *     is TunnelOpen.Opened -> open.stream.write { writeText("hello") }
 *     is TunnelOpen.Refused -> report(open.why)
 * }
 * ```
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public interface TunnelOpener {
    /**
     * Asks for a tunnel and waits for the answer: [TunnelOpen.Opened] with the stream, or [TunnelOpen.Refused] with the typed
     * reason. Nothing is thrown for a peer's answer or a connection that ended; a cancelled caller abandons the tunnel (it is
     * aborted if it had opened).
     */
    public suspend fun open(request: TunnelRequest): TunnelOpen

    /** Ends the connection (or every connection) this opener holds: its tunnels end as an abrupt close does. */
    public suspend fun close()
}

/** What a tunnel is asked for. */
@ExperimentalHttpApi
public sealed interface TunnelRequest {
    /** The origin the tunnel goes to. */
    public val authority: Authority

    /**
     * A switch to [protocol]: HTTP/1.1 sends `Upgrade: protocol` with `Connection: Upgrade` and takes a 101 (RFC 9110 section 7.8),
     * HTTP/2 sends an extended CONNECT with `:protocol` (RFC 8441 section 4) and takes a 2xx. [fields] are sent as given (no
     * `Host`, `Connection` or `Upgrade`: the opener writes those).
     */
    @Value
    public class Upgrade(
        override val authority: Authority,
        public val path: RequestTarget,
        public val protocol: ProtocolName,
        public val scheme: Scheme = Scheme.Https,
        public val fields: Fields = Fields.Empty,
    ) : TunnelRequest {
        override fun toString(): String = "TunnelRequest.Upgrade(${protocol.text} ${scheme.text}://${authority.text}${path.text})"
    }

    /**
     * A plain CONNECT tunnel to [authority], which must carry a port (RFC 9110 section 9.3.6): HTTP/1.1 only. HTTP/2 answers
     * [TunnelRefusal.NotSupported]: its plain CONNECT is not tunnelled here.
     */
    @Value
    public class Connect(
        override val authority: Authority,
    ) : TunnelRequest {
        override fun toString(): String = "TunnelRequest.Connect(${authority.text})"
    }
}

/** The answer to [TunnelOpener.open]. */
@ExperimentalHttpApi
@ExperimentalIoApi
public sealed interface TunnelOpen {
    /** The tunnel is open: [stream] carries its bytes. */
    @Value
    public class Opened(
        public val stream: TunnelStream,
    ) : TunnelOpen {
        override fun toString(): String = "TunnelOpen.Opened"
    }

    /** No tunnel, and [why]. */
    @Value
    public class Refused(
        public val why: TunnelRefusal,
    ) : TunnelOpen {
        override fun toString(): String = "TunnelOpen.Refused($why)"
    }
}

/** Why a tunnel did not open. A sealed set: the caller handles each, and none is a thrown exception. */
@ExperimentalHttpApi
public sealed interface TunnelRefusal {
    /**
     * The server answered the request without switching: its status and fields, as the answer's own head (a 426, a 404, a 403). The [head]
     * is a copy and the caller's: its fields are a `FieldList` in the connection's memory, which `release()` gives back.
     */
    @Value
    public class Declined(
        public val head: ResponseHead,
    ) : TunnelRefusal {
        override fun toString(): String = "TunnelRefusal.Declined(${head.status})"
    }

    /**
     * The server switched, but not to the protocol asked for: its `Upgrade` field names another or none (RFC 9110 section 7.8
     * requires the client to check). The connection was closed.
     */
    @Value
    public class WrongProtocol(
        public val head: ResponseHead,
    ) : TunnelRefusal {
        override fun toString(): String = "TunnelRefusal.WrongProtocol(${head.status})"
    }

    /**
     * The HTTP/2 server did not enable the extended CONNECT method: its SETTINGS carried no SETTINGS_ENABLE_CONNECT_PROTOCOL
     * of 1 (RFC 8441 section 3). Nothing was sent for the tunnel; another version or connection may do it.
     */
    public data object ExtendedConnectNotEnabled : TunnelRefusal

    /** This opener's version cannot do this kind of tunnel (a plain CONNECT over HTTP/2). */
    public data object NotSupported : TunnelRefusal

    /** The HTTP/2 connection runs as many streams as the server allows: try again once one ends, or use another connection. */
    public data object Busy : TunnelRefusal

    /**
     * No answer came: the connection could not be made, or ended first, as [failure] says (an `End`, or why no link was made); or it is
     * there and the server did not answer in time ([com.ditchoom.outcome.DeadlinePassed]): that tunnel was abandoned.
     */
    @Value
    public class Unavailable(
        public val failure: Failure,
    ) : TunnelRefusal {
        override fun toString(): String = "TunnelRefusal.Unavailable($failure)"
    }
}

/**
 * The stream of an open tunnel: the bytes in each direction, as every [BidiStream] has them. [closeWrite] ends our direction
 * (HTTP/2: END_STREAM, so the peer still sends; HTTP/1.1: the connection's FIN, which TCP half-closes, so the peer still sends
 * where it is a TCP peer that keeps reading after a FIN; a TLS tunnel's close_notify is the layer above's).
 *
 * An HTTP/2 tunnel's stream is an [H2PipeStream]: its `reset(H2StreamCode)` ends both directions (RST_STREAM).
 */
@ExperimentalHttpApi
@ExperimentalIoApi
@OptIn(InternalIoApi::class)
public interface TunnelStream : BidiStream {
    /** Ends our direction as described above. Its failures are those of a write: the tunnel or the connection ended first, or the wait passed. */
    override suspend fun closeWrite(): Outcome<Unit, TransferFailed>

    /** Ends the tunnel in order: [closeWrite], then the connection (HTTP/1.1) or the stream (HTTP/2) goes once the peer ends too. */
    public suspend fun close()

    /** Ends the tunnel at once, both directions: the connection is reset (HTTP/1.1) or RST_STREAM(CANCEL) goes (HTTP/2). Never suspends; idempotent. */
    public fun abort()
}
