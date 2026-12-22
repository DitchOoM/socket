package com.ditchoom.http

import com.ditchoom.outcome.Outcome

/** Which HTTP versions a call may use for an origin. */
@InternalHttpApi
public sealed interface Versions {
    /** Any version there is evidence for; today: ALPN. */
    public object Auto : Versions

    /** QUIC first, TCP after a head start; needs an HTTP/3 connector. */
    public object Http3First : Versions

    /** Exactly [version]; never falls back. */
    public class Only(
        public val version: HttpVersion,
    ) : Versions
}

/**
 * One connection of one version, on its lane. What the pool holds and starts exchanges on.
 *
 * Not yet here: `close(how: Shutdown): ShutdownReport` and the pool's reads (free stream slots, draining, ended and why). `Shutdown` and
 * `ShutdownReport` live in the root module, which `:http-core` cannot see; see the hand-over note of a11/h3-lane.
 */
@InternalHttpApi
public interface ClientConnection : ClientLane

/** Dials connections of the versions it makes: the seam for TLS per origin, a proxy, HTTP/3 and a test's network. */
@InternalHttpApi
public interface ClientConnector {
    /** A connection to [origin] of a version [versions] allows, or why there is none. */
    public suspend fun connect(
        origin: Origin,
        versions: Versions,
    ): Outcome<ClientConnection>
}
