package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.h3.DatagramQueueBound
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Value

/** Whether an HTTP/3 endpoint takes part in WebTransport, and within what bounds. */
@ExperimentalHttpApi
public sealed interface WebTransportUse {
    /** Not advertised: a client's connect fails with [com.ditchoom.webtransport.SessionNotOpened.BadSetup.NotEnabledLocally]; a server answers Extended CONNECT 501. */
    public data object Off : WebTransportUse

    /**
     * Advertised. The QUIC options the HTTP/3 entry points make are widened for it: datagrams on, and a client accepts the
     * bidirectional streams a server opens for a session.
     */
    @Value
    public class On(
        public val limits: WebTransportLimits = WebTransportLimits.Default,
    ) : WebTransportUse
}

/** The bounds one connection's WebTransport sessions run within. */
@ExperimentalIoApi
@Value
public class WebTransportLimits private constructor(
    /** Sessions the connection carries at once; a version without session flow control carries one. */
    public val sessions: UInt,
    /** Peer streams that may wait at once for their session to be established; one more is rejected. */
    public val heldStreams: UInt,
    /** Datagrams a session holds unread; past it the oldest is dropped and counted. */
    public val datagramQueue: DatagramQueueBound,
) {
    /** These limits carrying [sessions] at once. */
    public fun withSessions(sessions: UInt): WebTransportLimits = WebTransportLimits(sessions, heldStreams, datagramQueue)

    /** These limits letting [heldStreams] peer streams wait for their session. */
    public fun withHeldStreams(heldStreams: UInt): WebTransportLimits = WebTransportLimits(sessions, heldStreams, datagramQueue)

    /** These limits holding [datagramQueue] unread datagrams per session. */
    public fun withDatagramQueue(datagramQueue: DatagramQueueBound): WebTransportLimits =
        WebTransportLimits(sessions, heldStreams, datagramQueue)

    public companion object {
        /** One session, 16 held streams, the default datagram queue. */
        public val Default: WebTransportLimits = WebTransportLimits(1u, 16u, DatagramQueueBound.Default)
    }
}

/** What the QUIC connection under HTTP/3 must carry for this use. */
internal fun WebTransportUse.transport(): WebTransportTransport =
    when (this) {
        WebTransportUse.Off -> WebTransportTransport.Off
        is WebTransportUse.On -> WebTransportTransport.On
    }
