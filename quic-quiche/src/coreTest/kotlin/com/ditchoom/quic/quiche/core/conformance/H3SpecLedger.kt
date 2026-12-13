package com.ditchoom.quic.quiche.core.conformance

import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Deviation
import com.ditchoom.sansio.testkit.conformance.ExternalReason
import com.ditchoom.sansio.testkit.conformance.Ledger
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.ledger

/**
 * The h3spec 0.1.15 case list the lane is pinned to, verbatim: `http3/h3spec/cases.txt` is the committed snapshot of the
 * binary's own output, and a JVM test holds this list to it. The ledger below must account for every one, and for no other.
 */
internal val H3SPEC_CASES: List<CaseId.H3Spec> =
    listOf(
        CaseId.H3Spec("MUST send FLOW_CONTROL_ERROR if a STREAM frame with a large offset is received [Transport 4.1]"),
        CaseId.H3Spec("MUST send STREAM_LIMIT_ERROR if a stream ID exceeds the limit [Transport 4.6]"),
        CaseId.H3Spec("MUST send TRANSPORT_PARAMETER_ERROR if initial_source_connection_id is missing [Transport 7.3]"),
        CaseId.H3Spec("MUST send TRANSPORT_PARAMETER_ERROR if original_destination_connection_id is received [Transport 18.2]"),
        CaseId.H3Spec("MUST send TRANSPORT_PARAMETER_ERROR if preferred_address is received [Transport 18.2]"),
        CaseId.H3Spec("MUST send TRANSPORT_PARAMETER_ERROR if retry_source_connection_id is received [Transport 18.2]"),
        CaseId.H3Spec("MUST send TRANSPORT_PARAMETER_ERROR if stateless_reset_token is received [Transport 18.2]"),
        CaseId.H3Spec("MUST send TRANSPORT_PARAMETER_ERROR if a parameter value is malformed [Transport 18]"),
        CaseId.H3Spec("MUST send TRANSPORT_PARAMETER_ERROR if max_udp_payload_size < 1200 [Transport 7.4 and 18.2]"),
        CaseId.H3Spec("MUST send TRANSPORT_PARAMETER_ERROR if ack_delay_exponent > 20 [Transport 7.4 and 18.2]"),
        CaseId.H3Spec("MUST send TRANSPORT_PARAMETER_ERROR if max_ack_delay >= 2^14 [Transport 7.4 and 18.2]"),
        CaseId.H3Spec("MUST send TRANSPORT_PARAMETER_ERROR if initial_max_streams_bidi > 2^60 [Transport 18.2]"),
        CaseId.H3Spec("MUST send TRANSPORT_PARAMETER_ERROR if initial_max_streams_uni > 2^60 [Transport 18.2]"),
        CaseId.H3Spec("MUST send FRAME_ENCODING_ERROR if an ACK range reaches below zero [Transport 19.3.1]"),
        CaseId.H3Spec("SHOULD send PROTOCOL_VIOLATION on an ACK for a packet never sent [Transport 13.1]"),
        CaseId.H3Spec("MUST send FRAME_ENCODING_ERROR if a frame of unknown type is received [Transport 12.4]"),
        CaseId.H3Spec("MUST send FRAME_ENCODING_ERROR if a frame is cut short [Transport 12.4]"),
        CaseId.H3Spec("MUST send PROTOCOL_VIOLATION on no frames [Transport 12.4]"),
        CaseId.H3Spec("MUST send PROTOCOL_VIOLATION if reserved bits in Handshake are non-zero [Transport 17.2]"),
        CaseId.H3Spec("MUST send CRYPTO_BUFFER_EXCEEDED if CRYPTO data is buffered beyond the limit [Transport 7.5]"),
        CaseId.H3Spec("MUST send PROTOCOL_VIOLATION if PATH_CHALLENGE in Handshake is received [Transport 12.4]"),
        CaseId.H3Spec("MUST send PROTOCOL_VIOLATION if RETIRE_CONNECTION_ID for a sequence number never issued [Transport 19.16]"),
        CaseId.H3Spec("MUST send PROTOCOL_VIOLATION if STREAM_DATA_BLOCKED in Handshake is received [Transport 12.4]"),
        CaseId.H3Spec("MUST send PROTOCOL_VIOLATION if DATA_BLOCKED in Handshake is received [Transport 12.4]"),
        CaseId.H3Spec("MUST send PROTOCOL_VIOLATION if reserved bits in Short are non-zero [Transport 17.3.1]"),
        CaseId.H3Spec("MUST send STREAM_STATE_ERROR if RESET_STREAM is received for a send-only stream [Transport 19.4]"),
        CaseId.H3Spec("MUST send STREAM_STATE_ERROR if STOP_SENDING is received for a non-existing stream [Transport 19.5]"),
        CaseId.H3Spec("MUST send PROTOCOL_VIOLATION if NEW_TOKEN is received [Transport 19.7]"),
        CaseId.H3Spec(
            "MUST send STREAM_STATE_ERROR if it receives a STREAM frame for a locally-initiated stream that has not yet been created [Transport 19.8]",
        ),
        CaseId.H3Spec("MUST send STREAM_STATE_ERROR if it receives a STREAM frame for a send-only stream [Transport 19.8]"),
        CaseId.H3Spec(
            "MUST send STREAM_STATE_ERROR if MAX_STREAM_DATA is received for a stream that has not yet been created [Transport 19.10]",
        ),
        CaseId.H3Spec("MUST send STREAM_STATE_ERROR if MAX_STREAM_DATA is received for a receive-only stream [Transport 19.10]"),
        CaseId.H3Spec("MUST send FRAME_ENCODING_ERROR if invalid MAX_STREAMS is received [Transport 19.11]"),
        CaseId.H3Spec("MUST send STREAM_LIMIT_ERROR or FRAME_ENCODING_ERROR if invalid STREAMS_BLOCKED is received [Transport 19.14]"),
        CaseId.H3Spec("MUST send FRAME_ENCODING_ERROR if NEW_CONNECTION_ID with invalid Retire_Prior_To is received [Transport 19.15]"),
        CaseId.H3Spec("MUST send FRAME_ENCODING_ERROR if NEW_CONNECTION_ID with 0-byte CID is received [Transport 19.15]"),
        CaseId.H3Spec("MUST send PROTOCOL_VIOLATION if HANDSHAKE_DONE is received [Transport 19.20]"),
        CaseId.H3Spec("MUST send unexpected_message TLS alert if KeyUpdate in Handshake is received [TLS 6]"),
        CaseId.H3Spec("MUST send unexpected_message TLS alert if KeyUpdate in 1-RTT is received [TLS 6]"),
        CaseId.H3Spec("MUST send no_application_protocol TLS alert if no application protocols are supported [TLS 8.1]"),
        CaseId.H3Spec("MUST send missing_extension TLS alert if the quic_transport_parameters extension is not included [TLS 8.2]"),
        CaseId.H3Spec(
            "MUST send missing_extension TLS alert if only the draft quic_transport_parameters extension (0xffa5) is included [TLS 8.2]",
        ),
        CaseId.H3Spec("MUST send unexpected_message TLS alert if EndOfEarlyData is received [TLS 8.3]"),
        CaseId.H3Spec("MUST send PROTOCOL_VIOLATION if CRYPTO in 0-RTT is received [TLS 8.3]"),
        CaseId.H3Spec("MUST send H3_FRAME_UNEXPECTED if DATA is received before HEADERS [HTTP/3 4.1]"),
        CaseId.H3Spec("MUST send H3_MESSAGE_ERROR if a pseudo-header is duplicated [HTTP/3 4.3.1]"),
        CaseId.H3Spec("MUST send H3_MESSAGE_ERROR if mandatory pseudo-header fields are absent [HTTP/3 4.3.1]"),
        CaseId.H3Spec("MUST send H3_MESSAGE_ERROR if prohibited pseudo-header fields are present [HTTP/3 4.3]"),
        CaseId.H3Spec("MUST send H3_MESSAGE_ERROR if pseudo-header fields exist after fields [HTTP/3 4.3]"),
        CaseId.H3Spec("MUST treat a request with connection as malformed [HTTP/3 4.2]"),
        CaseId.H3Spec("MUST treat a request with keep-alive as malformed [HTTP/3 4.2]"),
        CaseId.H3Spec("MUST treat a request with proxy-connection as malformed [HTTP/3 4.2]"),
        CaseId.H3Spec("MUST treat a request with transfer-encoding as malformed [HTTP/3 4.2]"),
        CaseId.H3Spec("MUST treat a request with upgrade as malformed [HTTP/3 4.2]"),
        CaseId.H3Spec("MUST treat a request with te as malformed [HTTP/3 4.2]"),
        CaseId.H3Spec("MUST accept TE with trailers [HTTP/3 4.2]"),
        CaseId.H3Spec("MUST send H3_MISSING_SETTINGS if the first control frame is not SETTINGS [HTTP/3 6.2.1]"),
        CaseId.H3Spec("MUST send H3_FRAME_UNEXPECTED if a DATA frame is received on a control stream [HTTP/3 7.2.1]"),
        CaseId.H3Spec("MUST send H3_FRAME_UNEXPECTED if a HEADERS frame is received on a control stream [HTTP/3 7.2.2]"),
        CaseId.H3Spec("MUST send H3_FRAME_UNEXPECTED if a second SETTINGS frame is received [HTTP/3 7.2.4]"),
        CaseId.H3Spec("MUST send H3_SETTINGS_ERROR if HTTP/2 settings are included [HTTP/3 7.2.4.1]"),
        CaseId.H3Spec("MUST send H3_FRAME_ERROR if a SETTINGS frame stops mid-parameter [HTTP/3 7.1]"),
        CaseId.H3Spec("MUST NOT stop reading settings at a reserved identifier [HTTP/3 7.2.4.1]"),
        CaseId.H3Spec("treats a repeated setting identifier as an error whatever its value [HTTP/3 7.2.4]"),
        CaseId.H3Spec("MUST send H3_FRAME_UNEXPECTED if CANCEL_PUSH is received in a request stream [HTTP/3 7.2.3]"),
        CaseId.H3Spec("MUST send H3_FRAME_UNEXPECTED if PUSH_PROMISE is received [HTTP/3 7.2.5]"),
        CaseId.H3Spec("MUST send H3_ID_ERROR if CANCEL_PUSH names a push ID not allowed [HTTP/3 7.2.3]"),
        CaseId.H3Spec("MUST send H3_ID_ERROR if MAX_PUSH_ID goes down [HTTP/3 7.2.7]"),
        CaseId.H3Spec("MUST send H3_ID_ERROR if GOAWAY goes up [HTTP/3 5.2]"),
        CaseId.H3Spec("MUST send H3_FRAME_ERROR if MAX_PUSH_ID has octets after its push ID [HTTP/3 7.1]"),
        CaseId.H3Spec("MUST ignore a frame of unknown type, however long [HTTP/3 7.2.8]"),
        CaseId.H3Spec(
            "MUST send QPACK_DECOMPRESSION_FAILED if an invalid static table index exists in a field line representation [QPACK 3.1]",
        ),
        CaseId.H3Spec(
            "MUST send QPACK_DECOMPRESSION_FAILED if a field line references a dynamic table entry that is not there [QPACK 2.2.3]",
        ),
        CaseId.H3Spec("MUST send QPACK_DECOMPRESSION_FAILED if a field line is cut short [QPACK 2.2.3]"),
        CaseId.H3Spec("MUST send QPACK_DECOMPRESSION_FAILED if a Huffman string is badly padded [QPACK 4.1.2]"),
        CaseId.H3Spec("MUST NOT buffer an over-long frame on a control stream [HTTP/3 7.1]"),
        CaseId.H3Spec("MUST send QPACK_ENCODER_STREAM_ERROR if a new dynamic table capacity value exceeds the limit [QPACK 4.3.1]"),
        CaseId.H3Spec("MUST send H3_CLOSED_CRITICAL_STREAM if a control stream is closed [HTTP/3 6.2.1]"),
        CaseId.H3Spec("MUST send H3_STREAM_CREATION_ERROR if a second control stream is opened [HTTP/3 6.2.1]"),
        CaseId.H3Spec("MUST send H3_STREAM_CREATION_ERROR if a client opens a push stream [HTTP/3 6.2.2]"),
        CaseId.H3Spec("MUST send H3_STREAM_CREATION_ERROR if a second encoder stream is opened [QPACK 4.2]"),
        CaseId.H3Spec("MUST send H3_STREAM_CREATION_ERROR if a second decoder stream is opened [QPACK 4.2]"),
        CaseId.H3Spec("MUST send H3_CLOSED_CRITICAL_STREAM if an encoder stream is closed [QPACK 4.2]"),
        CaseId.H3Spec("MUST send H3_CLOSED_CRITICAL_STREAM if a decoder stream is closed [QPACK 4.2]"),
        CaseId.H3Spec("MUST send H3_CLOSED_CRITICAL_STREAM if an encoder stream ends inside an instruction [QPACK 4.2]"),
        CaseId.H3Spec("MUST send QPACK_DECODER_STREAM_ERROR if Insert Count Increment is 0 [QPACK 4.4.3]"),
    )

private fun h3(description: String) = CaseId.H3Spec(description)

/**
 * Where each of h3spec's 86 cases is accounted for: 14 transport rows (in process where the stack conforms to RFC 9000, a
 * pinned deviation where it does not), the cases an
 * existing test of ours stands for (HTTP/3 and QPACK, all common code in `:http3`), and the cases that stay with the
 * external run for a typed reason.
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
        externalOnly(
            h3("MUST send FLOW_CONTROL_ERROR if a STREAM frame with a large offset is received [Transport 4.1]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send STREAM_LIMIT_ERROR if a stream ID exceeds the limit [Transport 4.6]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send FRAME_ENCODING_ERROR if an ACK range reaches below zero [Transport 19.3.1]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("SHOULD send PROTOCOL_VIOLATION on an ACK for a packet never sent [Transport 13.1]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send FRAME_ENCODING_ERROR if a frame of unknown type is received [Transport 12.4]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(h3("MUST send PROTOCOL_VIOLATION on no frames [Transport 12.4]"), ExternalReason.TransportOwnedByQuiche)
        externalOnly(
            h3("MUST send CRYPTO_BUFFER_EXCEEDED if CRYPTO data is buffered beyond the limit [Transport 7.5]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send PROTOCOL_VIOLATION if PATH_CHALLENGE in Handshake is received [Transport 12.4]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send PROTOCOL_VIOLATION if RETIRE_CONNECTION_ID for a sequence number never issued [Transport 19.16]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send PROTOCOL_VIOLATION if STREAM_DATA_BLOCKED in Handshake is received [Transport 12.4]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send PROTOCOL_VIOLATION if DATA_BLOCKED in Handshake is received [Transport 12.4]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send STREAM_STATE_ERROR if RESET_STREAM is received for a send-only stream [Transport 19.4]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send STREAM_STATE_ERROR if STOP_SENDING is received for a non-existing stream [Transport 19.5]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(h3("MUST send PROTOCOL_VIOLATION if NEW_TOKEN is received [Transport 19.7]"), ExternalReason.TransportOwnedByQuiche)
        externalOnly(
            h3(
                "MUST send STREAM_STATE_ERROR if it receives a STREAM frame for a locally-initiated stream that has not yet been created [Transport 19.8]",
            ),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send STREAM_STATE_ERROR if it receives a STREAM frame for a send-only stream [Transport 19.8]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send STREAM_STATE_ERROR if MAX_STREAM_DATA is received for a stream that has not yet been created [Transport 19.10]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send STREAM_STATE_ERROR if MAX_STREAM_DATA is received for a receive-only stream [Transport 19.10]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send FRAME_ENCODING_ERROR if invalid MAX_STREAMS is received [Transport 19.11]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send STREAM_LIMIT_ERROR or FRAME_ENCODING_ERROR if invalid STREAMS_BLOCKED is received [Transport 19.14]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send FRAME_ENCODING_ERROR if NEW_CONNECTION_ID with invalid Retire_Prior_To is received [Transport 19.15]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send FRAME_ENCODING_ERROR if NEW_CONNECTION_ID with 0-byte CID is received [Transport 19.15]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send PROTOCOL_VIOLATION if HANDSHAKE_DONE is received [Transport 19.20]"),
            ExternalReason.TransportOwnedByQuiche,
        )
        externalOnly(
            h3("MUST send unexpected_message TLS alert if KeyUpdate in Handshake is received [TLS 6]"),
            ExternalReason.TlsAlertOwnedByBoringSsl,
        )
        externalOnly(
            h3("MUST send unexpected_message TLS alert if KeyUpdate in 1-RTT is received [TLS 6]"),
            ExternalReason.TlsAlertOwnedByBoringSsl,
        )
        externalOnly(
            h3("MUST send no_application_protocol TLS alert if no application protocols are supported [TLS 8.1]"),
            ExternalReason.TlsAlertOwnedByBoringSsl,
        )
        externalOnly(
            h3("MUST send missing_extension TLS alert if the quic_transport_parameters extension is not included [TLS 8.2]"),
            ExternalReason.TlsAlertOwnedByBoringSsl,
        )
        externalOnly(
            h3(
                "MUST send missing_extension TLS alert if only the draft quic_transport_parameters extension (0xffa5) is included [TLS 8.2]",
            ),
            ExternalReason.TlsAlertOwnedByBoringSsl,
        )
        externalOnly(
            h3("MUST send unexpected_message TLS alert if EndOfEarlyData is received [TLS 8.3]"),
            ExternalReason.TlsAlertOwnedByBoringSsl,
        )
        externalOnly(h3("MUST send PROTOCOL_VIOLATION if CRYPTO in 0-RTT is received [TLS 8.3]"), ExternalReason.ZeroRttNotOffered)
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
