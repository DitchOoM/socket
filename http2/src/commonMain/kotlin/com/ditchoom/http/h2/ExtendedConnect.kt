package com.ditchoom.http.h2

import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.sansio.Fields

/**
 * Whether the server enabled the extended CONNECT method (RFC 8441 §3), as its SETTINGS_ENABLE_CONNECT_PROTOCOL (0x8) said.
 * The parameter's initial value is 0: a server that never sends it has not enabled the method.
 */
@ExperimentalHttpApi
public sealed interface H2ConnectProtocol {
    /** The server's first SETTINGS frame has not been read: a client MUST NOT use the method yet (RFC 8441 §3). */
    public data object Unknown : H2ConnectProtocol

    /** The server's SETTINGS carried SETTINGS_ENABLE_CONNECT_PROTOCOL = 1. */
    public data object Enabled : H2ConnectProtocol

    /** The server's SETTINGS carried no such parameter, or 0. */
    public data object Disabled : H2ConnectProtocol
}

/**
 * The head of an extended CONNECT request (RFC 8441 §4): `:method` CONNECT with `:protocol` [protocol], and `:scheme`,
 * `:path` and `:authority` all present, as the RFC requires. [fields] are the other fields of the request (never `Host`, which
 * `:authority` replaces, and none HTTP/2 does not carry).
 */
@ExperimentalHttpApi
public class ExtendedConnect(
    /** `:protocol`: what runs inside the tunnel. */
    public val protocol: ProtocolName,
    /** `:scheme` of the target URI: [Scheme.Https] over TLS. */
    public val scheme: Scheme,
    /** `:authority`: the origin the tunnel goes to. */
    public val authority: Authority,
    /** `:path`: an origin-form target (`/chat`, `/`). */
    public val path: RequestTarget,
    public val fields: Fields = Fields.Empty,
) {
    /** The request as a head, for an observer's fact only: CONNECT does not take an origin-form target, so it reads as the GET of [path]. */
    internal fun asHead(): RequestHead = RequestHead(Method.Get, path, HttpVersion.Http2, fields)

    override fun toString(): String = "ExtendedConnect(${protocol.text} ${scheme.text}://${authority.text}${path.text})"
}

/** The slot of a stream that is an ordinary request. */
internal val NoExtended: ExtendedConnect =
    ExtendedConnect(ProtocolName.WebSocket, Scheme.Https, Authority("none"), RequestTarget.Root)

/** What [H2Client.tunnel] answered. A sealed set: every leaf is a way the tunnel did not open, or the stream it did. */
@ExperimentalHttpApi
public sealed interface H2TunnelOpen {
    /** The stream is open; its events carry the server's answer. */
    public class Opened(
        public val stream: H2Stream,
    ) : H2TunnelOpen {
        override fun toString(): String = "H2TunnelOpen.Opened(${stream.id})"
    }

    /** The server's SETTINGS have not been read: wait for them ([H2Client.connectProtocol]) and ask again. Nothing was sent. */
    public data object NotYetKnown : H2TunnelOpen

    /** The server did not enable the extended CONNECT method (RFC 8441 §3). Nothing was sent. */
    public data object NotEnabled : H2TunnelOpen

    /** As [H2Open.Busy]: every stream the connection may run is running. */
    public data object Busy : H2TunnelOpen

    /** As [H2Open.Closed]: the connection opens no more streams. */
    public data object Closed : H2TunnelOpen
}
