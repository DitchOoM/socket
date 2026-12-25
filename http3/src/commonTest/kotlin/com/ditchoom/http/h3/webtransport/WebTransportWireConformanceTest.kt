package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3MessageRules
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.bufferOf
import com.ditchoom.http.h3.client.validatePeerSettings
import com.ditchoom.http.h3.sectionOf
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Split
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportStreamCode

// WebTransport over HTTP/3's constants, codepoints, error-code mapping, SETTINGS and HTTP Datagram framing, as values: the
// rules that need no stream. A row computes a string from the code under test and holds it to the text the spec gives.
// The datagram rows take their bytes as a script (a datagram arrives whole, so they run at one split).

private class PureRow(
    val id: CaseId,
    val verdict: String,
    val bytes: List<Int>?,
    val run: (ReadBuffer?) -> String,
)

private fun hex(value: Long) = "0x" + value.toString(16)

private fun hex(value: Int) = "0x" + value.toString(16)

private fun List<Int>.toBuffer() = bufferOf(ByteArray(size) { this[it].toByte() })

private fun rows(): List<PureRow> {
    val rows = ArrayList<PureRow>()

    fun pure(
        id: CaseId,
        verdict: String,
        run: () -> String,
    ) {
        rows += PureRow(id, verdict, null) { run() }
    }

    fun datagram(
        id: CaseId,
        bytes: List<Int>,
        verdict: String,
    ) {
        rows += PureRow(id, verdict, bytes) { lent -> parseDatagram(lent!!) }
    }

    // ---- codepoints: the numbers a peer's implementation has to agree on ---------------------------------------------
    for (
    (section, name, expected, actual) in
    listOf(
        Codepoint("§4.2", "the unidirectional stream type", 0x54L, WebTransportWire.WT_UNI_STREAM_TYPE),
        Codepoint("§4.3", "the bidirectional stream signal (WT_STREAM)", 0x41L, WebTransportWire.WT_BIDI_STREAM_SIGNAL),
        Codepoint("§9.6", "WT_CLOSE_SESSION", 0x2843L, WebTransportWire.WT_CLOSE_SESSION),
        Codepoint("§9.6", "WT_DRAIN_SESSION", 0x78aeL, WebTransportWire.WT_DRAIN_SESSION),
        Codepoint("§9.6", "WT_MAX_STREAMS (bidirectional)", 0x190B4D3FL, WebTransportWire.WT_MAX_STREAMS_BIDI),
        Codepoint("§9.6", "WT_MAX_STREAMS (unidirectional)", 0x190B4D40L, WebTransportWire.WT_MAX_STREAMS_UNI),
        Codepoint("§9.6", "WT_MAX_DATA", 0x190B4D3DL, WebTransportWire.WT_MAX_DATA),
        Codepoint("§9.6", "WT_DATA_BLOCKED", 0x190B4D41L, WebTransportWire.WT_DATA_BLOCKED),
        Codepoint("§9.6", "WT_STREAMS_BLOCKED (bidirectional)", 0x190B4D43L, WebTransportWire.WT_STREAMS_BLOCKED_BIDI),
        Codepoint("§9.6", "WT_STREAMS_BLOCKED (unidirectional)", 0x190B4D44L, WebTransportWire.WT_STREAMS_BLOCKED_UNI),
        Codepoint("§9.5", "WT_BUFFERED_STREAM_REJECTED", 0x3994bd84L, WebTransportWire.WT_BUFFERED_STREAM_REJECTED),
        Codepoint("§9.5", "WT_SESSION_GONE", 0x170d7b68L, WebTransportWire.WT_SESSION_GONE),
        Codepoint("§9.5", "WT_FLOW_CONTROL_ERROR", 0x045d4487L, WebTransportWire.WT_FLOW_CONTROL_ERROR),
        Codepoint("§9.5", "WT_ALPN_ERROR", 0x0817b3ddL, WebTransportWire.WT_ALPN_ERROR),
        Codepoint("§9.5", "WT_REQUIREMENTS_NOT_MET", 0x212c0d48L, WebTransportWire.WT_REQUIREMENTS_NOT_MET),
        Codepoint("§9.5", "the first WT_APPLICATION_ERROR code", 0x52e4a40fa8dbL, WebTransportWire.WT_ERROR_BASE),
        Codepoint("§9.5", "the last WT_APPLICATION_ERROR code", 0x52e5ac983162L, WebTransportWire.WT_ERROR_LAST),
        Codepoint("§9.2", "SETTINGS_WT_ENABLED", 0x20b8933bL, Http3SettingId.WT_ENABLED),
        Codepoint("§9.2", "SETTINGS_WT_INITIAL_MAX_STREAMS_UNI", 0x2b64L, Http3SettingId.WT_INITIAL_MAX_STREAMS_UNI),
        Codepoint("§9.2", "SETTINGS_WT_INITIAL_MAX_STREAMS_BIDI", 0x2b65L, Http3SettingId.WT_INITIAL_MAX_STREAMS_BIDI),
        Codepoint("§9.2", "SETTINGS_WT_INITIAL_MAX_DATA", 0x2b61L, Http3SettingId.WT_INITIAL_MAX_DATA),
        Codepoint("§5.4", "WT_MAX_STREAM_DATA (draft-ietf-webtrans-http2 §6.6)", 0x190B4D3EL, WebTransportWire.WT_MAX_STREAM_DATA),
        Codepoint(
            "§5.4",
            "WT_STREAM_DATA_BLOCKED (draft-ietf-webtrans-http2 §6.9)",
            0x190B4D42L,
            WebTransportWire.WT_STREAM_DATA_BLOCKED,
        ),
    )
    ) {
        pure(wtId(section, "codepoint: $name is ${hex(expected)}"), hex(expected)) { hex(actual) }
    }
    pure(CaseId.Rfc(9297, "2.1.1", "codepoint: SETTINGS_H3_DATAGRAM is 0x33"), "0x33") { hex(Http3SettingId.H3_DATAGRAM) }
    pure(CaseId.Rfc(9297, "2.1", "codepoint: H3_DATAGRAM_ERROR is 0x33"), "0x33") { hex(Http3ErrorCode.DATAGRAM_ERROR) }
    pure(
        CaseId.Rfc(9220, "3", "codepoint: SETTINGS_ENABLE_CONNECT_PROTOCOL is 0x08"),
        "0x8",
    ) { hex(Http3SettingId.ENABLE_CONNECT_PROTOCOL) }
    pure(wtId("§3.2", "the upgrade token of this version is webtransport-h3"), "webtransport-h3") {
        WebTransportAdvertisement.protocolToken(WebTransportVersion.Draft17)
    }

    // ---- §4.4: WebTransport application error codes in the HTTP/3 code space -----------------------------------------
    pure(wtId("§4.4", "application code 0x00000000 is HTTP/3 code 0x52e4a40fa8db"), "0x52e4a40fa8db") {
        hex(WebTransportWire.toHttp3ErrorCode(0))
    }
    pure(wtId("§4.4", "application code 0xffffffff is HTTP/3 code 0x52e5ac983162"), "0x52e5ac983162") {
        hex(WebTransportWire.toHttp3ErrorCode(0xFFFF_FFFFL))
    }
    pure(wtId("§4.4", "no application code maps onto a reserved codepoint 0x1f * N + 0x21"), "none") {
        // every code of the first 200000 and the last 200000, and each side of every 2^k
        val probe = (0L..200_000L) + (0xFFFF_FFFFL - 200_000L..0xFFFF_FFFFL) + (1..31).flatMap { listOf((1L shl it) - 1, 1L shl it) }
        val reserved = probe.firstOrNull { n -> (WebTransportWire.toHttp3ErrorCode(n) - 0x21) % 0x1f == 0L }
        reserved?.let { hex(it) } ?: "none"
    }
    pure(wtId("§4.4", "the mapping is strictly increasing: two codes never share an HTTP/3 code"), "increasing") {
        var previous = WebTransportWire.toHttp3ErrorCode(0)
        var broken: Long? = null
        for (n in 1L..200_000L) {
            val now = WebTransportWire.toHttp3ErrorCode(n)
            if (now <= previous && broken == null) broken = n
            previous = now
        }
        broken?.let { "not at ${hex(it)}" } ?: "increasing"
    }
    pure(wtId("§4.4", "every application code survives the trip to an HTTP/3 code and back"), "round trip") {
        val probe = (0L..200_000L) + (0xFFFF_FFFFL - 200_000L..0xFFFF_FFFFL)
        val lost =
            probe.firstOrNull { n ->
                val back = WebTransportWire.decodeStreamCode(WebTransportWire.toHttp3ErrorCode(n))
                back != WebTransportStreamCode.Application(WebTransportAppErrorCode(n.toUInt()))
            }
        lost?.let { "lost ${hex(it)}" } ?: "round trip"
    }
    pure(wtId("§4.4", "the two HTTP/3 codes beside a reserved codepoint are two adjacent application codes"), "adjacent") {
        var failed: String? = null
        var checked = 0
        var h = WebTransportWire.WT_ERROR_BASE
        while (checked < 50 && failed == null) {
            if ((h - 0x21) % 0x1f == 0L) {
                val below = WebTransportWire.toWebTransportErrorCode(h - 1)
                val above = WebTransportWire.toWebTransportErrorCode(h + 1)
                if (above != below + 1) failed = "at ${hex(h)}: $below then $above"
                checked++
            }
            h += 1
        }
        failed ?: "adjacent"
    }
    pure(wtId("§4.4", "a code on a reserved codepoint inside the range is not an application code"), "Other") {
        var h = WebTransportWire.WT_ERROR_BASE
        while ((h - 0x21) % 0x1f != 0L) h++
        val decoded = WebTransportWire.decodeStreamCode(h)
        if (decoded is WebTransportStreamCode.Other && decoded.wire == h) "Other" else decoded.toString()
    }
    pure(wtId("§4.4", "a code below the range, and one above it, are reset codes with no application code"), "Other, Other") {
        val below = WebTransportWire.decodeStreamCode(WebTransportWire.WT_ERROR_BASE - 1)
        val above = WebTransportWire.decodeStreamCode(WebTransportWire.WT_ERROR_LAST + 1)
        "${(below as? WebTransportStreamCode.Other)?.let { "Other" }}, ${(above as? WebTransportStreamCode.Other)?.let { "Other" }}"
    }
    pure(wtId("§4.4", "an HTTP/3 code outside WebTransport's range is delivered as a reset with no application code"), "Other(0x10c)") {
        WebTransportWire.decodeStreamCode(Http3ErrorCode.REQUEST_CANCELLED).let {
            (it as? WebTransportStreamCode.Other)?.let { o -> "Other(${hex(o.wire)})" }
                ?: it.toString()
        }
    }
    pure(
        wtId("§6", "WT_SESSION_GONE and WT_BUFFERED_STREAM_REJECTED are named, not application codes"),
        "SessionGone, BufferedStreamRejected",
    ) {
        "${WebTransportWire.decodeStreamCode(
            WebTransportWire.WT_SESSION_GONE,
        )}, ${WebTransportWire.decodeStreamCode(WebTransportWire.WT_BUFFERED_STREAM_REJECTED)}"
    }

    // ---- RFC 9297 §2.1: the HTTP/3 Datagram of a session --------------------------------------------------------------
    datagram(CaseId.Rfc(9297, "2.1", "Quarter Stream ID 0, then the payload unmodified"), listOf(0, 7, 8, 9), "session 0, payload 3")
    datagram(CaseId.Rfc(9297, "2.1", "an empty payload is allowed"), listOf(5), "session 20, payload 0")
    datagram(
        CaseId.Rfc(9297, "2.1", "the Quarter Stream ID is a varint of any width, wider than needed included"),
        listOf(0x40, 0x05, 1),
        "session 20, payload 1",
    )
    datagram(
        CaseId.Rfc(9297, "2.1", "the largest legal Quarter Stream ID, 2^60-1"),
        listOf(0xCF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 1),
        "session 4611686018427387900, payload 1",
    )
    datagram(
        CaseId.Rfc(9297, "2.1", "a Quarter Stream ID of 2^60 is an H3_DATAGRAM_ERROR connection error"),
        listOf(0xD0, 0, 0, 0, 0, 0, 0, 0, 1),
        "QuarterIdTooLarge(1152921504606846976) closes with 0x33",
    )
    datagram(
        CaseId.Rfc(9297, "2.1", "the largest varint as a Quarter Stream ID is an H3_DATAGRAM_ERROR connection error"),
        listOf(0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF),
        "QuarterIdTooLarge(4611686018427387903) closes with 0x33",
    )
    datagram(
        CaseId.Rfc(9297, "2.1", "a datagram too short to hold its Quarter Stream ID is an H3_DATAGRAM_ERROR connection error"),
        emptyList(),
        "TooShort closes with 0x33",
    )
    datagram(
        CaseId.Rfc(9297, "2.1", "a datagram that ends inside its Quarter Stream ID varint is an H3_DATAGRAM_ERROR connection error"),
        listOf(0x80, 0, 0),
        "TooShort closes with 0x33",
    )
    pure(
        wtId(
            "§4.5",
            "a session's id is its Quarter Stream ID times four, so the CONNECT stream's id is a client-initiated bidirectional one",
        ),
        "0, 4, 400, 4611686018427387900",
    ) {
        listOf(0L, 1L, 100L, (1L shl 60) - 1).joinToString { sessionIdOfQuarter(it).toString() }
    }
    pure(wtId("§4.5", "a CONNECT stream id divides by four exactly into the Quarter Stream ID"), "0, 1, 100") {
        listOf(0L, 4L, 400L).joinToString { WebTransportWire.quarterStreamId(it).toString() }
    }

    // ---- RFC 9297 §2.1.1 and draft-17 §3.1: SETTINGS we judge ---------------------------------------------------------
    fun settings(vararg entries: Pair<Long, Long>) = entries.map { Http3Setting(it.first, it.second) }

    fun validated(entries: List<Http3Setting>): String =
        try {
            validatePeerSettings(entries)
            "accepted"
        } catch (e: Http3StreamException) {
            "H3_SETTINGS_ERROR ${hex(e.errorCode)} ${e.violation}"
        }
    pure(CaseId.Rfc(9297, "2.1.1", "SETTINGS_H3_DATAGRAM of 1 is accepted"), "accepted") {
        validated(
            settings(
                Http3SettingId.H3_DATAGRAM to 1,
            ),
        )
    }
    pure(CaseId.Rfc(9297, "2.1.1", "SETTINGS_H3_DATAGRAM of 0 is accepted"), "accepted") {
        validated(
            settings(
                Http3SettingId.H3_DATAGRAM to 0,
            ),
        )
    }
    for (value in listOf(2L, 0x33L, 1L shl 40)) {
        pure(
            CaseId.Rfc(9297, "2.1.1", "SETTINGS_H3_DATAGRAM of $value terminates the connection with H3_SETTINGS_ERROR"),
            "H3_SETTINGS_ERROR 0x109 DatagramSettingOutOfRange(value=$value)",
        ) { validated(settings(Http3SettingId.H3_DATAGRAM to value)) }
    }
    pure(
        CaseId.Rfc(9114, "7.2.4.1", "a duplicate setting is H3_SETTINGS_ERROR, a duplicated H3_DATAGRAM too"),
        "H3_SETTINGS_ERROR 0x109 DuplicateSetting(identifier=51)",
    ) {
        validated(settings(Http3SettingId.H3_DATAGRAM to 1, Http3SettingId.H3_DATAGRAM to 1))
    }
    pure(CaseId.Rfc(9114, "7.2.4.1", "SETTINGS identifiers unknown to us, GREASE included, are ignored"), "accepted") {
        validated(settings(0x1f * 5 + 0x21L to 9, 0xdeadL to 1, Http3SettingId.WT_ENABLED to 1))
    }

    // ---- draft-17 §3.1, §7.1: judging a peer's SETTINGS and transport parameters ---------------------------------------
    val ok = PeerTransport(PeerDatagrams.Allowed, ReliableReset.Available)

    fun judged(
        sender: SettingsSender,
        entries: List<Http3Setting>,
        local: ReliableReset = ReliableReset.Available,
        peer: PeerTransport = ok,
    ) = WebTransportPeer.evaluate(entries, sender, local, peer).toString()
    val serverOk = settings(Http3SettingId.ENABLE_CONNECT_PROTOCOL to 1, Http3SettingId.H3_DATAGRAM to 1, Http3SettingId.WT_ENABLED to 1)
    pure(
        wtId("§3.1", "a server with WT_ENABLED, Extended CONNECT and HTTP Datagrams, and both transport parameters, offers this version"),
        "Supported(version=Draft17)",
    ) {
        judged(SettingsSender.Server, serverOk)
    }
    pure(
        wtId("§3.1", "a client establishes no session if the server's SETTINGS lack Extended CONNECT"),
        "Lacking(missing=[ExtendedConnect])",
    ) {
        judged(SettingsSender.Server, settings(Http3SettingId.H3_DATAGRAM to 1, Http3SettingId.WT_ENABLED to 1))
    }
    pure(
        wtId("§3.1", "SETTINGS_ENABLE_CONNECT_PROTOCOL other than 1 does not enable Extended CONNECT"),
        "Lacking(missing=[ExtendedConnect])",
    ) {
        judged(
            SettingsSender.Server,
            settings(
                Http3SettingId.ENABLE_CONNECT_PROTOCOL to 2,
                Http3SettingId.H3_DATAGRAM to 1,
                Http3SettingId.WT_ENABLED to 1,
            ),
        )
    }
    pure(wtId("§3.1", "a client establishes no session if the server's SETTINGS lack HTTP Datagrams"), "Lacking(missing=[HttpDatagrams])") {
        judged(SettingsSender.Server, settings(Http3SettingId.ENABLE_CONNECT_PROTOCOL to 1, Http3SettingId.WT_ENABLED to 1))
    }
    pure(wtId("§3.1", "HTTP Datagrams set to 0 are not enabled"), "Lacking(missing=[HttpDatagrams])") {
        judged(
            SettingsSender.Server,
            settings(
                Http3SettingId.ENABLE_CONNECT_PROTOCOL to 1,
                Http3SettingId.H3_DATAGRAM to 0,
                Http3SettingId.WT_ENABLED to 1,
            ),
        )
    }
    pure(
        wtId("§3.1", "a client establishes no session if the server's max_datagram_frame_size is 0 or absent"),
        "Lacking(missing=[TransportDatagrams])",
    ) {
        judged(SettingsSender.Server, serverOk, peer = PeerTransport(PeerDatagrams.Absent, ReliableReset.Available))
    }
    pure(
        wtId("§3.1", "a client establishes no session if the server has no reset_stream_at transport parameter"),
        "Lacking(missing=[ReliableReset])",
    ) {
        judged(SettingsSender.Server, serverOk, peer = PeerTransport(PeerDatagrams.Allowed, ReliableReset.Unavailable))
    }
    pure(
        wtId("§3.1", "a client establishes no session if it has no reset_stream_at transport parameter itself"),
        "Lacking(missing=[ReliableReset])",
    ) {
        judged(SettingsSender.Server, serverOk, local = ReliableReset.Unavailable)
    }
    pure(
        wtId("§3.1", "a server's SETTINGS_WT_ENABLED above 1 is H3_SETTINGS_ERROR"),
        "Malformed(violation=WebTransportEnabledOutOfRange(value=2))",
    ) {
        judged(
            SettingsSender.Server,
            settings(
                Http3SettingId.ENABLE_CONNECT_PROTOCOL to 1,
                Http3SettingId.H3_DATAGRAM to 1,
                Http3SettingId.WT_ENABLED to 2,
            ),
        )
    }
    pure(wtId("§3.1", "a server's SETTINGS_WT_ENABLED of 0 offers nothing"), "Lacking(missing=[WebTransportSetting])") {
        judged(
            SettingsSender.Server,
            settings(
                Http3SettingId.ENABLE_CONNECT_PROTOCOL to 1,
                Http3SettingId.H3_DATAGRAM to 1,
                Http3SettingId.WT_ENABLED to 0,
            ),
        )
    }
    pure(wtId("§7.1", "a client that sends no SETTINGS_WT_ENABLED names this version"), "Supported(version=Draft17)") {
        judged(SettingsSender.Client, settings(Http3SettingId.H3_DATAGRAM to 1))
    }
    pure(wtId("§3.1", "a client without HTTP Datagrams has not enabled WebTransport"), "Lacking(missing=[HttpDatagrams])") {
        judged(SettingsSender.Client, emptyList())
    }
    pure(wtId("§7.1", "a client naming only a draft codepoint this version replaced is served that draft"), "Supported(version=Legacy)") {
        judged(SettingsSender.Client, settings(Http3SettingId.H3_DATAGRAM to 1, Http3SettingId.ENABLE_WEBTRANSPORT to 1))
    }
    pure(
        wtId("§3.1", "a server's SETTINGS (us): Extended CONNECT, HTTP Datagrams and WT_ENABLED, and no flow-control setting"),
        "[0x8=1, 0x33=1, 0x20b8933b=1, 0xc671706a=3, 0x2b603742=1]",
    ) {
        WebTransportAdvertisement.server(3u, ReliableReset.Available).joinToString(prefix = "[", postfix = "]") {
            "${hex(it.identifier)}=${it.value}"
        }
    }
    pure(wtId("§3.1", "a server without reset_stream_at (us) offers no WT_ENABLED"), "[0x8=1, 0x33=1, 0xc671706a=3, 0x2b603742=1]") {
        WebTransportAdvertisement.server(3u, ReliableReset.Unavailable).joinToString(prefix = "[", postfix = "]") {
            "${hex(it.identifier)}=${it.value}"
        }
    }
    pure(
        wtId("§3.1", "a client's SETTINGS (us): HTTP Datagrams, and no Extended CONNECT"),
        "[0x33=1, 0x20b8933b=1, 0xc671706a=0, 0x2b603742=1]",
    ) {
        WebTransportAdvertisement
            .client(
                ReliableReset.Available,
            ).joinToString(prefix = "[", postfix = "]") { "${hex(it.identifier)}=${it.value}" }
    }

    // ---- draft-17 §3.2, RFC 9220 §3: the Extended CONNECT request ------------------------------------------------------
    fun request(vararg fields: Pair<String, String>): String =
        try {
            Http3MessageRules.request(sectionOf(fields.map { QpackHeaderField(it.first, it.second) }))
            "accepted"
        } catch (e: Http3StreamException) {
            "stream error ${hex(e.errorCode)} ${e.violation}"
        }
    val full =
        arrayOf(
            ":method" to "CONNECT",
            ":protocol" to "webtransport-h3",
            ":scheme" to "https",
            ":authority" to "example.test",
            ":path" to "/wt",
        )
    pure(
        wtId("§3.2", "an Extended CONNECT with :protocol, :scheme https, :authority and :path is a request"),
        "accepted",
    ) { request(*full) }
    pure(wtId("§3.2", "an Extended CONNECT without :path is malformed"), "stream error 0x10e MissingPseudoHeader(name=:path)") {
        request(*full.filterNot { it.first == ":path" }.toTypedArray())
    }
    pure(wtId("§3.2", "an Extended CONNECT without :scheme is malformed"), "stream error 0x10e MissingPseudoHeader(name=:scheme)") {
        request(*full.filterNot { it.first == ":scheme" }.toTypedArray())
    }
    pure(wtId("§3.2", "an Extended CONNECT with an empty :path is malformed"), "stream error 0x10e EmptyPseudoHeader(name=:path)") {
        request(*full.map { if (it.first == ":path") ":path" to "" else it }.toTypedArray())
    }
    pure(
        wtId("§3.2", "an Extended CONNECT names its host in :authority, not in Host alone"),
        "stream error 0x10e MissingPseudoHeader(name=:authority)",
    ) {
        request(*full.filterNot { it.first == ":authority" }.toTypedArray(), "host" to "example.test")
    }
    pure(
        wtId("§3.2", "an Extended CONNECT whose :authority is no host is malformed"),
        "stream error 0x10e InvalidFieldValue(name=:authority, fault=ForbiddenCharacter)",
    ) {
        request(*full.map { if (it.first == ":authority") ":authority" to "u@example.test" else it }.toTypedArray())
    }
    pure(
        wtId("§3.2", "an Extended CONNECT with two :protocol fields is malformed"),
        "stream error 0x10e DuplicatePseudoHeader(name=:protocol)",
    ) {
        request(*(full + (":protocol" to "webtransport-h3")))
    }
    return rows
}

private data class Codepoint(
    val section: String,
    val name: String,
    val expected: Long,
    val actual: Long,
)

private fun parseDatagram(lent: ReadBuffer): String {
    var outcome = "unparsed"
    readQuarterId(
        lent,
        { quarter -> outcome = "session ${sessionIdOfQuarter(quarter)}, payload ${lent.remaining()}" },
        { violation ->
            val what =
                when (violation) {
                    DatagramViolation.TooShort -> "TooShort"
                    is DatagramViolation.QuarterIdTooLarge -> "QuarterIdTooLarge(${violation.quarter})"
                }
            outcome = "$what closes with ${hex(violation.errorCode)}"
        },
    )
    return outcome
}

internal class WebTransportWireConformanceTest : ConformanceTable<String>("webtransport-wire") {
    override val workBudget get() = WorkBudget(base = 16, perByte = 3)

    private val table = rows()

    override val cases: List<Case<String>> =
        table.map { row ->
            Case(
                row.id,
                script { row.bytes?.let { peer(it.toBuffer()) } },
                row.verdict,
            )
        }

    // A datagram arrives whole, and every other row has no bytes.
    override fun splitsOf(case: Case<String>): List<Split> = listOf(Split.Whole)

    override fun observe(
        case: Case<String>,
        steps: List<Step>,
    ): String {
        val row = table.first { it.id == case.id }
        val lent = steps.filterIsInstance<Step.Peer>().firstOrNull()?.bytes
        return row.run(if (row.bytes == null) null else lent ?: emptyList<Int>().toBuffer())
    }
}
