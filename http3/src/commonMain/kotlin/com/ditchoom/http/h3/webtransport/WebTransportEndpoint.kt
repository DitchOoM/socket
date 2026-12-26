package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.DatagramQueueBound
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.transport.TransportConfig

/**
 * One HTTP/3 connection's WebTransport side, for either role: its sessions, the router that hands the peer's streams to
 * them, and the demux that hands them the connection's datagrams.
 */
internal class WebTransportEndpoint(
    val sessions: WebTransportSessions,
    holds: WebTransportStreamHolds,
    config: TransportConfig,
    /** The sessions this end lets the connection carry at once. */
    val sessionLimit: UInt = 1u,
    private val datagramQueue: DatagramQueueBound = DatagramQueueBound.Default,
) {
    val link: QuicLink get() = sessions.link
    val router: WebTransportStreamRouter = WebTransportStreamRouter(sessions, holds, config)
    val demux: WebTransportDatagramDemux = WebTransportDatagramDemux(link, link.bufferFactory)

    /** [session]'s datagrams, delivered as [delivery] says, from now until it ends. */
    fun datagramsOf(
        session: WebTransportSessionCore,
        carried: LinkDatagrams.Negotiated,
        delivery: WebTransportDatagramDelivery,
    ): SessionDatagrams =
        when (delivery) {
            WebTransportDatagramDelivery.Queued -> demux.registerQueued(session, carried, datagramQueue)
            is WebTransportDatagramDelivery.Direct -> demux.registerDirect(session, carried, delivery.receiver)
        }

    /** The peer sent GOAWAY: every session is asked to wind down. */
    fun connectionGoingAway() = sessions.live().forEach { it.connectionGoingAway() }

    /** Routes the connection's datagrams until none will arrive; a malformed one is handed to [violated] as HTTP/3's violation. */
    suspend fun routeDatagrams(violated: suspend (Http3Violation) -> Unit) {
        when (val end = demux.run()) {
            is DatagramDemuxEnd.Stopped -> Unit
            is DatagramDemuxEnd.Violated ->
                violated(
                    when (val why = end.violation) {
                        DatagramViolation.TooShort -> Http3Violation.Datagram.DatagramTooShort
                        is DatagramViolation.QuarterIdTooLarge -> Http3Violation.Datagram.DatagramQuarterIdTooLarge(why.quarter)
                    },
                )
        }
    }

    /** A session's peer committing a connection error (an unexpected frame on a CONNECT stream) is handed to [violated], once. */
    fun routeEscalations(violated: suspend (Http3Violation) -> Unit) = sessions.onConnectionError(violated)

    /** Whether the peer's transport parameters carry what WebTransport needs of them, or the connection's end. */
    fun peerTransport(): PeerTransportSeen =
        when (val room = link.peerDatagramRoom()) {
            is PeerDatagramRoom.Negotiated ->
                PeerTransportSeen.Seen(PeerTransport(PeerDatagrams.Allowed, ReliableReset.Unavailable), room.datagrams)
            PeerDatagramRoom.NotNegotiated ->
                PeerTransportSeen.Seen(PeerTransport(PeerDatagrams.Absent, ReliableReset.Unavailable), LinkDatagrams.NotNegotiated)
            is PeerDatagramRoom.ConnectionEnded -> PeerTransportSeen.ConnectionEnded(room)
        }

    companion object {
        /** The side [limits] describe, over [link]. */
        fun of(
            link: QuicLink,
            limits: WebTransportLimits,
            config: TransportConfig,
        ): WebTransportEndpoint =
            WebTransportEndpoint(
                WebTransportSessions(WebTransportSessionLimit(limits.sessions), link),
                WebTransportStreamHolds(limits.heldStreams),
                config,
                limits.sessions,
                limits.datagramQueue,
            )

        /** What this end has of reliable reset: quiche offers no `reset_stream_at`, so [WebTransportVersion.Draft17] is never advertised. */
        val LocalReliableReset: ReliableReset = ReliableReset.Unavailable
    }
}

/** What [WebTransportEndpoint.peerTransport] saw. */
internal sealed interface PeerTransportSeen {
    /** The peer's transport is [transport], and the connection's datagrams are [datagrams] (negotiated exactly when [transport] allows them). */
    class Seen(
        val transport: PeerTransport,
        val datagrams: LinkDatagrams,
    ) : PeerTransportSeen

    class ConnectionEnded(
        val room: PeerDatagramRoom.ConnectionEnded,
    ) : PeerTransportSeen
}

/** The WebTransport side [use] asks for over [link], or [WebTransportRouting.Off]. */
internal fun WebTransportUse.routing(
    link: QuicLink,
    config: TransportConfig,
): WebTransportRouting =
    when (this) {
        WebTransportUse.Off -> WebTransportRouting.Off
        is WebTransportUse.On -> WebTransportRouting.On(WebTransportEndpoint.of(link, limits, config))
    }
