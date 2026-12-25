// Third-party notice: THIRD_PARTY_NOTICES/h3spec.md
package com.ditchoom.quic.quiche.core.conformance

import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Deviation
import com.ditchoom.sansio.testkit.conformance.Ledger
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.ledger

private fun h3(description: String) = CaseId.H3Spec(description)

/**
 * Where each of h3spec's 86 cases is accounted for: 44 rows of our own in process (the first 15, [H3SPEC_TRANSPORT_ROWS], and
 * the 29 more of [H3SPEC_PORTED_ROWS]: a row holds the stack to the RFC where it conforms, and pins the deviation where it
 * does not) and 42 the existing tests of ours stand for (HTTP/3 and QPACK, all common code in `:http3`). No case is left to the
 * external run: it stays in CI as a cross-check of the same list, run against the real tool's own bytes.
 *
 * The rows of both tables are in common test code, with no socket and no real time. h3spec tests servers only; the rows run
 * against our client too, where the RFC puts the same duty on a client ([PortedRow.client]), and against every state a
 * connection can be in ([H3SpecStateTests]).
 */
internal val H3SPEC_LEDGER: Ledger =
    ledger("h3spec", H3SPEC_CASES) {
        for (row in H3SPEC_TRANSPORT_ROWS) {
            if (row.conforms) {
                inProcess("h3spec-transport", row.id)
            } else {
                deviates("h3spec-transport", row.id, Deviation(row.rfc, row.required.toString(), row.pinned.toString()))
            }
        }
        for (row in H3SPEC_PORTED_ROWS) {
            if (row.conforms) {
                inProcess("h3spec-transport", row.id)
            } else {
                deviates("h3spec-transport", row.id, Deviation(row.rfc, row.required.toString(), row.pinned.toString()))
            }
        }
        inTests(
            h3("MUST send H3_FRAME_UNEXPECTED if DATA is received before HEADERS [HTTP/3 4.1]"),
            "Http3ServerConnectionTests#request_dataFrameBeforeHeaders_isFrameUnexpected",
        )
        inTests(
            h3("MUST send H3_MESSAGE_ERROR if a pseudo-header is duplicated [HTTP/3 4.3.1]"),
            "Http3MalformedMessageTests#theServerHoldsEveryRequestRuleAtEveryByte row 'duplicate :method'",
        )
        inTests(
            h3("MUST send H3_MESSAGE_ERROR if mandatory pseudo-header fields are absent [HTTP/3 4.3.1]"),
            "Http3MalformedMessageTests#theServerHoldsEveryRequestRuleAtEveryByte rows 'no :method', 'no :scheme', 'no :path', 'a CONNECT without :authority'",
        )
        inTests(
            h3("MUST send H3_MESSAGE_ERROR if prohibited pseudo-header fields are present [HTTP/3 4.3]"),
            "Http3MalformedMessageTests#theServerHoldsEveryRequestRuleAtEveryByte rows 'unknown pseudo-header', 'a response pseudo-header in a request'",
        )
        inTests(
            h3("MUST send H3_MESSAGE_ERROR if pseudo-header fields exist after fields [HTTP/3 4.3]"),
            "Http3MalformedMessageTests#theServerHoldsEveryRequestRuleAtEveryByte row 'pseudo-header after a regular field'",
        )
        inTests(
            h3("MUST treat a request with connection as malformed [HTTP/3 4.2]"),
            "Http3MalformedMessageTests#theServerHoldsEveryRequestRuleAtEveryByte row 'connection' (te: other than trailers)",
        )
        inTests(
            h3("MUST treat a request with keep-alive as malformed [HTTP/3 4.2]"),
            "Http3MalformedMessageTests#theServerHoldsEveryRequestRuleAtEveryByte row 'keep-alive' (te: other than trailers)",
        )
        inTests(
            h3("MUST treat a request with proxy-connection as malformed [HTTP/3 4.2]"),
            "Http3MalformedMessageTests#theServerHoldsEveryRequestRuleAtEveryByte row 'proxy-connection' (te: other than trailers)",
        )
        inTests(
            h3("MUST treat a request with transfer-encoding as malformed [HTTP/3 4.2]"),
            "Http3MalformedMessageTests#theServerHoldsEveryRequestRuleAtEveryByte row 'transfer-encoding' (te: other than trailers)",
        )
        inTests(
            h3("MUST treat a request with upgrade as malformed [HTTP/3 4.2]"),
            "Http3MalformedMessageTests#theServerHoldsEveryRequestRuleAtEveryByte row 'upgrade' (te: other than trailers)",
        )
        inTests(
            h3("MUST treat a request with te as malformed [HTTP/3 4.2]"),
            "Http3MalformedMessageTests#theServerHoldsEveryRequestRuleAtEveryByte row 'te' (te: other than trailers)",
        )
        inTests(
            h3("MUST accept TE with trailers [HTTP/3 4.2]"),
            "Http3MalformedMessageTests#theServerHoldsEveryRequestRuleAtEveryByte row 'te: trailers is the one te allowed'",
        )
        inTests(
            h3("MUST send H3_MISSING_SETTINGS if the first control frame is not SETTINGS [HTTP/3 6.2.1]"),
            "Http3ServerConnectionTests#control_firstFrameNotSettings_isMissingSettings",
        )
        inTests(
            h3("MUST send H3_FRAME_UNEXPECTED if a DATA frame is received on a control stream [HTTP/3 7.2.1]"),
            "Http3ServerConnectionTests#control_dataFrameOnControlStream_isFrameUnexpected",
        )
        inTests(
            h3("MUST send H3_FRAME_UNEXPECTED if a HEADERS frame is received on a control stream [HTTP/3 7.2.2]"),
            "Http3ServerConnectionTests#control_headersFrameOnControlStream_isFrameUnexpected",
        )
        inTests(
            h3("MUST send H3_FRAME_UNEXPECTED if a second SETTINGS frame is received [HTTP/3 7.2.4]"),
            "Http3ServerConnectionTests#control_secondSettingsFrame_isFrameUnexpected",
        )
        inTests(
            h3("MUST send H3_SETTINGS_ERROR if HTTP/2 settings are included [HTTP/3 7.2.4.1]"),
            "Http3ServerConnectionTests#control_reservedHttp2SettingIdentifier_isSettingsError",
            "Http3ConformanceCorpusTests#settings_reservedHttp2Identifiers_areSettingsError",
        )
        inTests(
            h3("MUST send H3_FRAME_ERROR if a SETTINGS frame stops mid-parameter [HTTP/3 7.1]"),
            "Http3ServerConnectionTests#control_settingsFrameStoppingMidParameter_isFrameError",
        )
        inTests(
            h3("MUST NOT stop reading settings at a reserved identifier [HTTP/3 7.2.4.1]"),
            "Http3ServerConnectionTests#control_greaseSettingThenAReservedHttp2Identifier_isSettingsError",
        )
        inTests(
            h3("treats a repeated setting identifier as an error whatever its value [HTTP/3 7.2.4]"),
            "Http3ServerConnectionTests#control_duplicateSettingIdentifier_isSettingsError",
            "Http3ConformanceCorpusTests#settings_duplicateIdentifier_isSettingsError",
        )
        inTests(
            h3("MUST send H3_FRAME_UNEXPECTED if CANCEL_PUSH is received in a request stream [HTTP/3 7.2.3]"),
            "Http3ClientProtocolRulesTests#aCancelPushOnARequestStreamIsFrameUnexpected_howeverItsPayloadReads",
        )
        inTests(
            h3("MUST send H3_FRAME_UNEXPECTED if PUSH_PROMISE is received [HTTP/3 7.2.5]"),
            "Http3ServerConnectionTests#control_pushPromiseOnControlStream_isFrameUnexpected",
        )
        inTests(
            h3("MUST send H3_ID_ERROR if CANCEL_PUSH names a push ID not allowed [HTTP/3 7.2.3]"),
            "Http3ClientProtocolRulesTests#aCancelPushForAPushNeverPromisedIsAnIdError",
        )
        inTests(
            h3("MUST send H3_ID_ERROR if MAX_PUSH_ID goes down [HTTP/3 7.2.7]"),
            "Http3ClientProtocolRulesTests#aMaxPushIdThatGoesDownIsAnIdError_oneThatHoldsIsNot",
        )
        inTests(
            h3("MUST send H3_ID_ERROR if GOAWAY goes up [HTTP/3 5.2]"),
            "Http3ClientProtocolRulesTests#aGoawayThatGoesUpIsAnIdError_oneThatHoldsIsNot",
        )
        inTests(
            h3("MUST send H3_FRAME_ERROR if MAX_PUSH_ID has octets after its push ID [HTTP/3 7.1]"),
            "Http3ConformanceCorpusTests#frame_trailingBytesPastFields_isFrameError",
        )
        inTests(
            h3("MUST ignore a frame of unknown type, however long [HTTP/3 7.2.8]"),
            "Http3ServerConnectionTests#control_unknownFrameOf40000Bytes_isSkippedWhole_andTheNextFrameIsRead",
        )
        inTests(
            h3("MUST send QPACK_DECOMPRESSION_FAILED if an invalid static table index exists in a field line representation [QPACK 3.1]"),
            "Http3ConformanceCorpusTests#qpack_malformedFieldSections_areDecompressionFailed",
        )
        inTests(
            h3("MUST send QPACK_DECOMPRESSION_FAILED if a field line references a dynamic table entry that is not there [QPACK 2.2.3]"),
            "Http3ConformanceCorpusTests#qpack_malformedFieldSections_areDecompressionFailed",
        )
        inTests(
            h3("MUST send QPACK_DECOMPRESSION_FAILED if a field line is cut short [QPACK 2.2.3]"),
            "Http3ConformanceCorpusTests#qpack_malformedFieldSections_areDecompressionFailed",
        )
        inTests(
            h3("MUST send QPACK_DECOMPRESSION_FAILED if a Huffman string is badly padded [QPACK 4.1.2]"),
            "Http3ConformanceCorpusTests#qpack_malformedFieldSections_areDecompressionFailed",
        )
        inTests(
            h3("MUST NOT buffer an over-long frame on a control stream [HTTP/3 7.1]"),
            "Http3StreamReaderTests#nextFrame_aControlFrameDeclaredPastTheReadBound_isRefusedOnItsHeaderAlone",
        )
        inTests(
            h3("MUST send QPACK_ENCODER_STREAM_ERROR if a new dynamic table capacity value exceeds the limit [QPACK 4.3.1]"),
            "Http3ClientProtocolRulesTests#aStaticServerReadsTheQpackStreamsItKeepsNoTableFor",
            "Http3ServerConnectionTests#aBadClientEncoderInstructionAbortsTheConnection",
        )
        inTests(
            h3("MUST send H3_CLOSED_CRITICAL_STREAM if a control stream is closed [HTTP/3 6.2.1]"),
            "Http3ServerConnectionTests#aClientThatClosesItsControlStreamAbortsTheConnection",
        )
        inTests(
            h3("MUST send H3_STREAM_CREATION_ERROR if a second control stream is opened [HTTP/3 6.2.1]"),
            "Http3ServerConnectionTests#control_secondInstance_isStreamCreationError",
        )
        inTests(
            h3("MUST send H3_STREAM_CREATION_ERROR if a client opens a push stream [HTTP/3 6.2.2]"),
            "Http3ClientProtocolRulesTests#aClientPushStreamIsAStreamCreationError",
        )
        inTests(
            h3("MUST send H3_STREAM_CREATION_ERROR if a second encoder stream is opened [QPACK 4.2]"),
            "Http3ServerConnectionTests#qpackEncoderStream_secondInstance_isStreamCreationError",
        )
        inTests(
            h3("MUST send H3_STREAM_CREATION_ERROR if a second decoder stream is opened [QPACK 4.2]"),
            "Http3ServerConnectionTests#qpackDecoderStream_secondInstance_isStreamCreationError",
        )
        inTests(
            h3("MUST send H3_CLOSED_CRITICAL_STREAM if an encoder stream is closed [QPACK 4.2]"),
            "Http3ServerConnectionTests#aClientThatClosesItsQpackEncoderStreamAbortsTheConnection",
        )
        inTests(
            h3("MUST send H3_CLOSED_CRITICAL_STREAM if a decoder stream is closed [QPACK 4.2]"),
            "Http3ServerConnectionTests#aClientThatClosesItsQpackDecoderStreamAbortsTheConnection",
        )
        inTests(
            h3("MUST send H3_CLOSED_CRITICAL_STREAM if an encoder stream ends inside an instruction [QPACK 4.2]"),
            "Http3ClientProtocolRulesTests#aQpackStreamEndingInsideAnInstructionIsAClosedCriticalStream",
            "Http3ConformanceCorpusTests#qpack_encoderStreamTruncatedInstruction_isClosedCriticalStream",
        )
        inTests(
            h3("MUST send QPACK_DECODER_STREAM_ERROR if Insert Count Increment is 0 [QPACK 4.4.3]"),
            "Http3ClientProtocolRulesTests#aStaticServerReadsTheQpackStreamsItKeepsNoTableFor",
            "Http3ServerConnectionTests#aBadClientDecoderInstructionAbortsTheConnection",
        )
    }

/** The build's check that [H3SPEC_LEDGER] accounts for every pinned h3spec case and names only rows that exist. */
internal class H3SpecLedgerTest : LedgerSuite() {
    override val tables: List<ConformanceTable<*>> = listOf(H3SpecTransportTable())
    override val ledger: Ledger = H3SPEC_LEDGER
}
