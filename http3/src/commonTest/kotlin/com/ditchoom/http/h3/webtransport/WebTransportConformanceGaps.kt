package com.ditchoom.http.h3.webtransport

import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import kotlin.test.Test
import kotlin.test.assertEquals

// What the WebTransport and HTTP Datagram tables do not drive at the sans-io layer, and why. A rule listed here is either
// held by an existing test (named) that runs the real components over a fake connection, or cannot be reached without a
// peer, a clock or a transport this layer does not have. None is a rule we skip because it is hard.

internal sealed interface GapReason {
    /** Existing tests in this module hold the rule, over the real components on a fake QUIC connection. */
    data class HeldBy(
        val tests: List<String>,
    ) : GapReason

    /** The rule is about what flow control does once enabled, and this release never enables it (draft-17 §5.1: it needs both ends' SETTINGS_WT_INITIAL_MAX_*). */
    data object FlowControlNotOffered : GapReason

    /** Only the real peer shows it: another implementation's bytes, a browser, a kernel. */
    data object RealPeer : GapReason

    /** The rule binds the transport (QUIC), which quiche owns. */
    data object TransportOwned : GapReason

    /** The rule is not a requirement on an endpoint's behaviour (an intermediary's, a SHOULD about advice). */
    data object NotAnEndpointRule : GapReason
}

internal class Gap(
    val spec: String,
    val rule: String,
    val reason: GapReason,
)

internal val webTransportGaps: List<Gap> =
    listOf(
        Gap("RFC 9297 §3.2", "DATAGRAM capsule delivered as an HTTP Datagram", GapReason.NotAnEndpointRule),
        Gap("RFC 9297 §3.4", "Capsule-Protocol header field (WebTransport ignores it, draft-17 §3.2)", GapReason.NotAnEndpointRule),
        Gap("RFC 9297 §3.5", "intermediaries forward unknown capsules and convert datagrams", GapReason.NotAnEndpointRule),
        Gap(
            "RFC 9297 §2.1",
            "a datagram for a stream that has ended, or never was, is dropped (counted, never an error)",
            GapReason.HeldBy(listOf("WebTransportDatagramDemuxTests")),
        ),
        Gap(
            "RFC 9297 §2.1.1",
            "QUIC DATAGRAM frames are not sent until H3_DATAGRAM was sent and received as 1",
            GapReason.HeldBy(listOf("WebTransportDatagramSendTests", "WebTransportPeerSupportTests")),
        ),
        Gap(
            "draft-17 §3.1",
            "0-RTT: a client discards retained WebTransport settings",
            GapReason.HeldBy(listOf("WebTransportAdvertisementTests")),
        ),
        Gap(
            "draft-17 §3.2",
            "the client waits for the server's SETTINGS before its CONNECT; a server holds CONNECT until the client's SETTINGS",
            GapReason.HeldBy(listOf("WebTransportClientRoutingTests", "WebTransportServerRoutingTests")),
        ),
        Gap(
            "draft-17 §3.2",
            "capsules sent before the 2xx are processed once accepted, dropped if rejected",
            GapReason.HeldBy(listOf("WebTransportSessionTableTests")),
        ),
        Gap(
            "draft-17 §3.2",
            "403 on a failed Origin check, 405 for a resource without WebTransport",
            GapReason.HeldBy(listOf("WebTransportServerRoutingTests")),
        ),
        Gap(
            "draft-17 §3.3",
            "WT-Available-Protocols / WT-Protocol negotiation and WT_ALPN_ERROR",
            GapReason.HeldBy(listOf("WebTransportSubprotocolTests")),
        ),
        Gap("draft-17 §4.4", "RESET_STREAM_AT with a Reliable Size covering the header (the QUIC frame)", GapReason.TransportOwned),
        Gap(
            "draft-17 §4.6",
            "limits on buffered datagrams and streams",
            GapReason.HeldBy(listOf("WebTransportDatagramRingTests", "WebTransportServerRoutingTests")),
        ),
        Gap(
            "draft-17 §4.7",
            "a client that received GOAWAY opens no new session; a GOAWAY drains the sessions",
            GapReason.HeldBy(listOf("WebTransportDrainOrderTests", "WebTransportSessionPeerEndTests")),
        ),
        Gap("draft-17 §4.8", "TLS exporter with the WebTransport context", GapReason.RealPeer),
        Gap(
            "draft-17 §5.1",
            "more than one session on a connection without flow control: the excess CONNECT is reset with H3_REQUEST_REJECTED",
            GapReason.HeldBy(listOf("WebTransportSessionTableTests", "WebTransportConnectRetryTests")),
        ),
        Gap(
            "draft-17 §5.2-§5.6",
            "session flow control: WT_MAX_STREAMS, WT_MAX_DATA and the blocked capsules' effect, WT_FLOW_CONTROL_ERROR",
            GapReason.FlowControlNotOffered,
        ),
        Gap(
            "draft-17 §6",
            "on the session's end every stream of the session is reset and stopped with WT_SESSION_GONE and no new datagram or stream is opened",
            GapReason.HeldBy(listOf("WebTransportSessionStreamsTests")),
        ),
        Gap(
            "draft-17 §6",
            "a CONNECT stream's reset or STOP_SENDING ends the session, with the peer's code",
            GapReason.HeldBy(listOf("WebTransportSessionPeerEndTests")),
        ),
        Gap(
            "draft-17 §6",
            "the CONNECTION_CLOSE waits until the CONNECT streams are closed (SHOULD)",
            GapReason.HeldBy(listOf("WebTransportSessionLocalEndTests")),
        ),
        Gap(
            "draft-17 §7.1",
            "the draft-version negotiation across several SETTINGS_WT_ENABLED codepoints",
            GapReason.HeldBy(listOf("WebTransportPeerSupportTests")),
        ),
        Gap(
            "RFC 9114 §4.1.2 / draft-17 §4.3",
            "a frame that has no place on an established session's CONNECT stream is a connection error, here a stream error with the same code (the session has no path to its connection)",
            GapReason.HeldBy(listOf("this table: webtransport-connect-stream, frame rows")),
        ),
    )

class WebTransportConformanceTablesTest {
    @Test
    fun theTablesNameEveryRowOnceAcrossThemAndEveryGapOnce() {
        val tables: List<ConformanceTable<*>> =
            listOf(
                WebTransportConnectStreamConformanceTest(),
                WebTransportWireConformanceTest(),
                WebTransportStreamHeaderConformanceTest(),
            )
        val ids = tables.flatMap { table -> table.cases.map { it.id } }
        assertEquals(ids.size, ids.toSet().size, "a row id is used by two tables, or twice in one")
        println(
            "webtransport conformance: ${tables.joinToString { "${it.name} ${it.cases.size} rows" }}; ${webTransportGaps.size} gaps named",
        )
        assertEquals(webTransportGaps.size, webTransportGaps.map { it.spec to it.rule }.toSet().size, "a gap is named twice")
    }
}
