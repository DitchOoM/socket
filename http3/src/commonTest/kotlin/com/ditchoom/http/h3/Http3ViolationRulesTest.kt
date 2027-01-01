package com.ditchoom.http.h3

import com.ditchoom.buffer.bytes
import com.ditchoom.http.testkit.rules.BadMessageRows
import com.ditchoom.http.testkit.rules.RfcSections
import com.ditchoom.http.testkit.rules.Wire
import com.ditchoom.outcome.End
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Every rule of HTTP/3 has a code and a place that exists in the RFC it names (or the draft, for WebTransport), a path that is written
 * out and a group it is in, and the rules that are a shared [com.ditchoom.http.BadMessage] kind give the kind the table says.
 */
class Http3ViolationRulesTest {
    /**
     * The path of every rule, written out: not the class name, which a shrinker shortens. A new rule is a compile error until it is
     * here, and a new rule cannot be made without a [Http3Violation.code] and a [Http3Violation.spec]: the supertype asks for both.
     */
    private fun pathOf(rule: Http3Violation): String =
        when (rule) {
            is Http3Violation.Frame.MalformedFrame -> "Http3/Frame/MalformedFrame"
            Http3Violation.Frame.FrameSizeExceedsAddressableRange -> "Http3/Frame/FrameSizeExceedsAddressableRange"
            is Http3Violation.Frame.FrameTruncatedAtEnd -> "Http3/Frame/FrameTruncatedAtEnd"
            Http3Violation.Frame.VarIntTruncatedAtEnd -> "Http3/Frame/VarIntTruncatedAtEnd"
            is Http3Violation.Placement.ReservedHttp2Frame -> "Http3/Placement/ReservedHttp2Frame"
            Http3Violation.Placement.SecondSettingsFrame -> "Http3/Placement/SecondSettingsFrame"
            Http3Violation.Placement.PriorityUpdateFromServer -> "Http3/Placement/PriorityUpdateFromServer"
            Http3Violation.Placement.MaxPushIdFromServer -> "Http3/Placement/MaxPushIdFromServer"
            Http3Violation.Placement.PushPromiseOnControlStream -> "Http3/Placement/PushPromiseOnControlStream"
            is Http3Violation.Placement.UnexpectedFrame -> "Http3/Placement/UnexpectedFrame"
            is Http3Violation.Settings.ReservedHttp2Setting -> "Http3/Settings/ReservedHttp2Setting"
            is Http3Violation.Settings.DuplicateSetting -> "Http3/Settings/DuplicateSetting"
            is Http3Violation.Settings.FirstControlFrameNotSettings -> "Http3/Settings/FirstControlFrameNotSettings"
            is Http3Violation.Fields.FieldNameNotLowercase -> "Http3/Fields/FieldNameNotLowercase"
            is Http3Violation.Fields.InvalidFieldName -> "Http3/Fields/InvalidFieldName"
            is Http3Violation.Fields.InvalidFieldValue -> "Http3/Fields/InvalidFieldValue"
            is Http3Violation.Fields.ConnectionSpecificField -> "Http3/Fields/ConnectionSpecificField"
            is Http3Violation.Fields.FieldSectionTooLarge -> "Http3/Fields/FieldSectionTooLarge"
            is Http3Violation.Fields.TooManyFields -> "Http3/Fields/TooManyFields"
            is Http3Violation.Fields.FieldSectionExceedsPeerLimit -> "Http3/Fields/FieldSectionExceedsPeerLimit"
            is Http3Violation.PseudoHeaders.MissingPseudoHeader -> "Http3/PseudoHeaders/MissingPseudoHeader"
            Http3Violation.PseudoHeaders.MissingAuthority -> "Http3/PseudoHeaders/MissingAuthority"
            is Http3Violation.PseudoHeaders.InvalidAuthority -> "Http3/PseudoHeaders/InvalidAuthority"
            is Http3Violation.PseudoHeaders.EmptyPseudoHeader -> "Http3/PseudoHeaders/EmptyPseudoHeader"
            is Http3Violation.PseudoHeaders.DuplicatePseudoHeader -> "Http3/PseudoHeaders/DuplicatePseudoHeader"
            is Http3Violation.PseudoHeaders.PseudoHeaderAfterRegularField -> "Http3/PseudoHeaders/PseudoHeaderAfterRegularField"
            is Http3Violation.PseudoHeaders.UnexpectedPseudoHeader -> "Http3/PseudoHeaders/UnexpectedPseudoHeader"
            Http3Violation.PseudoHeaders.StatusPseudoHeaderMissing -> "Http3/PseudoHeaders/StatusPseudoHeaderMissing"
            is Http3Violation.PseudoHeaders.StatusNotNumeric -> "Http3/PseudoHeaders/StatusNotNumeric"
            Http3Violation.PseudoHeaders.SecondHost -> "Http3/PseudoHeaders/SecondHost"
            Http3Violation.PseudoHeaders.HostNotAuthority -> "Http3/PseudoHeaders/HostNotAuthority"
            is Http3Violation.Message.StreamEndedBeforeHeaders -> "Http3/Message/StreamEndedBeforeHeaders"
            is Http3Violation.Message.InvalidContentLength -> "Http3/Message/InvalidContentLength"
            is Http3Violation.Message.ContentLengthMismatch -> "Http3/Message/ContentLengthMismatch"
            Http3Violation.Streams.ControlStreamEndedBeforeSettings -> "Http3/Streams/ControlStreamEndedBeforeSettings"
            is Http3Violation.Streams.QpackStreamReset -> "Http3/Streams/QpackStreamReset"
            is Http3Violation.Streams.ClosedCriticalStream -> "Http3/Streams/ClosedCriticalStream"
            is Http3Violation.Streams.DuplicateCriticalStream -> "Http3/Streams/DuplicateCriticalStream"
            Http3Violation.Streams.PushStreamFromClient -> "Http3/Streams/PushStreamFromClient"
            Http3Violation.Ids.PushDisabled -> "Http3/Ids/PushDisabled"
            is Http3Violation.Ids.PriorityUpdateIdInvalid -> "Http3/Ids/PriorityUpdateIdInvalid"
            is Http3Violation.Ids.MaxPushIdDecreased -> "Http3/Ids/MaxPushIdDecreased"
            is Http3Violation.Ids.GoawayIncreased -> "Http3/Ids/GoawayIncreased"
            is Http3Violation.Ids.GoawayNotRequestStream -> "Http3/Ids/GoawayNotRequestStream"
            is Http3Violation.Ids.CancelPushNotPromised -> "Http3/Ids/CancelPushNotPromised"
            is Http3Violation.Ids.CancelPushNotGranted -> "Http3/Ids/CancelPushNotGranted"
            is Http3Violation.Qpack.QpackDecompressionFailed -> "Http3/Qpack/QpackDecompressionFailed"
            is Http3Violation.Qpack.QpackSetCapacityExceedsMax -> "Http3/Qpack/QpackSetCapacityExceedsMax"
            is Http3Violation.Qpack.QpackEncoderRelativeIndexMissing -> "Http3/Qpack/QpackEncoderRelativeIndexMissing"
            is Http3Violation.Qpack.QpackStaticNameIndexOutOfRange -> "Http3/Qpack/QpackStaticNameIndexOutOfRange"
            is Http3Violation.Qpack.QpackInsertExceedsCapacity -> "Http3/Qpack/QpackInsertExceedsCapacity"
            is Http3Violation.Qpack.QpackInsertCountIncrementPastInserts -> "Http3/Qpack/QpackInsertCountIncrementPastInserts"
            is Http3Violation.Qpack.QpackSectionAckWithoutOutstanding -> "Http3/Qpack/QpackSectionAckWithoutOutstanding"
            is Http3Violation.Qpack.MalformedQpackInstruction -> "Http3/Qpack/MalformedQpackInstruction"
            is Http3Violation.Qpack.QpackInstructionTruncated -> "Http3/Qpack/QpackInstructionTruncated"
            is Http3Violation.Qpack.QpackInstructionOverReadBound -> "Http3/Qpack/QpackInstructionOverReadBound"
            is Http3Violation.Qpack.QpackBlockedStreamsExceeded -> "Http3/Qpack/QpackBlockedStreamsExceeded"
            is Http3Violation.Abuse.FrameOverReadBound -> "Http3/Abuse/FrameOverReadBound"
            is Http3Violation.Abuse.NothingButIgnored -> "Http3/Abuse/NothingButIgnored"
            is Http3Violation.Abuse.TooManyStreamsGivenUp -> "Http3/Abuse/TooManyStreamsGivenUp"
            is Http3Violation.Abuse.TooManyCancellationsOwed -> "Http3/Abuse/TooManyCancellationsOwed"
            is Http3Violation.WebTransportH3.WebTransportEnabledOutOfRange -> "Http3/WebTransportH3/WebTransportEnabledOutOfRange"
            Http3Violation.WebTransportH3.WebTransportCloseCapsuleTooShort -> "Http3/WebTransportH3/WebTransportCloseCapsuleTooShort"
            is Http3Violation.WebTransportH3.WebTransportCloseReasonNotUtf8 -> "Http3/WebTransportH3/WebTransportCloseReasonNotUtf8"
            is Http3Violation.WebTransportH3.WebTransportCloseReasonTooLong -> "Http3/WebTransportH3/WebTransportCloseReasonTooLong"
            is Http3Violation.WebTransportH3.WebTransportDrainNotEmpty -> "Http3/WebTransportH3/WebTransportDrainNotEmpty"
            is Http3Violation.WebTransportH3.WebTransportCapsuleProhibited -> "Http3/WebTransportH3/WebTransportCapsuleProhibited"
            Http3Violation.WebTransportH3.WebTransportBytesAfterClose -> "Http3/WebTransportH3/WebTransportBytesAfterClose"
            is Http3Violation.WebTransportH3.WebTransportCapsuleTruncated -> "Http3/WebTransportH3/WebTransportCapsuleTruncated"
            Http3Violation.WebTransportH3.WebTransportStreamSignalOutOfPlace -> "Http3/WebTransportH3/WebTransportStreamSignalOutOfPlace"
            is Http3Violation.WebTransportH3.WebTransportSessionIdInvalid -> "Http3/WebTransportH3/WebTransportSessionIdInvalid"
            is Http3Violation.WebTransportH3.ServerBidiStreamNotWebTransport -> "Http3/WebTransportH3/ServerBidiStreamNotWebTransport"
            Http3Violation.UdpTunnelH3.UdpTunnelContextIdCut -> "Http3/UdpTunnelH3/UdpTunnelContextIdCut"
            is Http3Violation.UdpTunnelH3.UdpTunnelPayloadTooLong -> "Http3/UdpTunnelH3/UdpTunnelPayloadTooLong"
            is Http3Violation.UdpTunnelH3.UdpTunnelCapsuleTruncated -> "Http3/UdpTunnelH3/UdpTunnelCapsuleTruncated"
            Http3Violation.UdpTunnelH3.UdpRelayContextZero -> "Http3/UdpTunnelH3/UdpRelayContextZero"
            Http3Violation.UdpTunnelH3.UdpRelayNoAddress -> "Http3/UdpTunnelH3/UdpRelayNoAddress"
            is Http3Violation.UdpTunnelH3.UdpRelayCapsuleMalformed -> "Http3/UdpTunnelH3/UdpRelayCapsuleMalformed"
            is Http3Violation.UdpTunnelH3.UdpRelayAnswersUnread -> "Http3/UdpTunnelH3/UdpRelayAnswersUnread"
            Http3Violation.Datagram.DatagramTooShort -> "Http3/Datagram/DatagramTooShort"
            is Http3Violation.Datagram.DatagramQuarterIdTooLarge -> "Http3/Datagram/DatagramQuarterIdTooLarge"
            is Http3Violation.Datagram.DatagramSettingOutOfRange -> "Http3/Datagram/DatagramSettingOutOfRange"
            is Http3Violation.StreamResetByPeer -> "Http3/StreamResetByPeer"
            is Http3Violation.PeerStreamDeadlineExpired -> "Http3/PeerStreamDeadlineExpired"
            is Http3Violation.QpackPumpDeadlineExpired -> "Http3/QpackPumpDeadlineExpired"
            Http3Violation.ConnectionClosedBeforeSettings -> "Http3/ConnectionClosedBeforeSettings"
            is Http3Violation.ControlStreamError -> "Http3/ControlStreamError"
        }

    private class Pin(
        val rule: Http3Violation,
        val code: String,
        val section: String,
    )

    /**
     * Every rule once, with the code it puts on the wire and the place in its document that says so, written out: a change to either shows
     * in a review of this table, which the existence check of [RfcSections] alone cannot do. The table says what the rules say today;
     * where a place or a code is in doubt the RFC text decides, and this table is changed with it.
     */
    private val pins: List<Pin> = pinList()

    private fun pinList(): List<Pin> =
        listOf(
            Pin(Http3Violation.Frame.MalformedFrame(), "H3_FRAME_ERROR", "RFC 9114 section 7.1"),
            Pin(Http3Violation.Frame.FrameSizeExceedsAddressableRange, "H3_FRAME_ERROR", "RFC 9114 section 7.1"),
            Pin(Http3Violation.Frame.FrameTruncatedAtEnd(1.bytes), "H3_FRAME_ERROR", "RFC 9114 section 7.1"),
            Pin(Http3Violation.Frame.VarIntTruncatedAtEnd, "H3_FRAME_ERROR", "RFC 9114 section 6.2"),
            Pin(Http3Violation.Placement.ReservedHttp2Frame(1L), "H3_FRAME_UNEXPECTED", "RFC 9114 section 7.2.8"),
            Pin(Http3Violation.Placement.SecondSettingsFrame, "H3_FRAME_UNEXPECTED", "RFC 9114 section 7.2.4"),
            Pin(Http3Violation.Placement.PriorityUpdateFromServer, "H3_FRAME_UNEXPECTED", "RFC 9218 section 7.2"),
            Pin(Http3Violation.Placement.MaxPushIdFromServer, "H3_FRAME_UNEXPECTED", "RFC 9114 section 7.2.7"),
            Pin(Http3Violation.Placement.PushPromiseOnControlStream, "H3_FRAME_UNEXPECTED", "RFC 9114 section 7.2.5"),
            Pin(
                Http3Violation.Placement.UnexpectedFrame(1L, Http3FrameContext.CONTROL_STREAM),
                "H3_FRAME_UNEXPECTED",
                "RFC 9114 section 4.1",
            ),
            Pin(Http3Violation.Settings.ReservedHttp2Setting(1L), "H3_SETTINGS_ERROR", "RFC 9114 section 7.2.4.1"),
            Pin(Http3Violation.Settings.DuplicateSetting(1L), "H3_SETTINGS_ERROR", "RFC 9114 section 7.2.4"),
            Pin(Http3Violation.Settings.FirstControlFrameNotSettings(1L), "H3_MISSING_SETTINGS", "RFC 9114 section 6.2.1"),
            Pin(Http3Violation.Fields.FieldNameNotLowercase("x"), "H3_MESSAGE_ERROR", "RFC 9114 section 4.2"),
            Pin(Http3Violation.Fields.InvalidFieldName("x"), "H3_MESSAGE_ERROR", "RFC 9114 section 4.1.2"),
            Pin(
                Http3Violation.Fields.InvalidFieldValue("x", Http3Violation.Fields.FieldValueFault.ForbiddenCharacter),
                "H3_MESSAGE_ERROR",
                "RFC 9114 section 4.1.2",
            ),
            Pin(Http3Violation.Fields.ConnectionSpecificField("x"), "H3_MESSAGE_ERROR", "RFC 9114 section 4.2"),
            Pin(Http3Violation.Fields.FieldSectionTooLarge(1.bytes), "H3_MESSAGE_ERROR", "RFC 9114 section 4.2.2"),
            Pin(Http3Violation.Fields.TooManyFields(1), "H3_MESSAGE_ERROR", "RFC 9114 section 4.2.2"),
            Pin(Http3Violation.Fields.FieldSectionExceedsPeerLimit(1.bytes, 1.bytes), "H3_MESSAGE_ERROR", "RFC 9114 section 4.2.2"),
            Pin(Http3Violation.PseudoHeaders.MissingPseudoHeader("x"), "H3_MESSAGE_ERROR", "RFC 9114 section 4.3.1"),
            Pin(Http3Violation.PseudoHeaders.MissingAuthority, "H3_MESSAGE_ERROR", "RFC 9114 section 4.3.1"),
            Pin(Http3Violation.PseudoHeaders.InvalidAuthority("host"), "H3_MESSAGE_ERROR", "RFC 9114 section 4.3.1"),
            Pin(Http3Violation.PseudoHeaders.EmptyPseudoHeader("x"), "H3_MESSAGE_ERROR", "RFC 9114 section 4.3.1"),
            Pin(Http3Violation.PseudoHeaders.DuplicatePseudoHeader("x"), "H3_MESSAGE_ERROR", "RFC 9114 section 4.3.1"),
            Pin(Http3Violation.PseudoHeaders.PseudoHeaderAfterRegularField("x"), "H3_MESSAGE_ERROR", "RFC 9114 section 4.3"),
            Pin(Http3Violation.PseudoHeaders.UnexpectedPseudoHeader("x"), "H3_MESSAGE_ERROR", "RFC 9114 section 4.3"),
            Pin(Http3Violation.PseudoHeaders.StatusPseudoHeaderMissing, "H3_MESSAGE_ERROR", "RFC 9114 section 4.3.2"),
            Pin(Http3Violation.PseudoHeaders.StatusNotNumeric("x"), "H3_MESSAGE_ERROR", "RFC 9114 section 4.3.2"),
            Pin(Http3Violation.PseudoHeaders.SecondHost, "H3_MESSAGE_ERROR", "RFC 9112 section 3.2"),
            Pin(Http3Violation.PseudoHeaders.HostNotAuthority, "H3_MESSAGE_ERROR", "RFC 9114 section 4.3.1"),
            Pin(
                Http3Violation.Message.StreamEndedBeforeHeaders(Http3FrameContext.CONTROL_STREAM),
                "H3_REQUEST_INCOMPLETE",
                "RFC 9114 section 4.1",
            ),
            Pin(Http3Violation.Message.InvalidContentLength("x"), "H3_MESSAGE_ERROR", "RFC 9114 section 4.1.2"),
            Pin(Http3Violation.Message.ContentLengthMismatch(1L, 1L), "H3_MESSAGE_ERROR", "RFC 9114 section 4.1.2"),
            Pin(Http3Violation.Streams.ControlStreamEndedBeforeSettings, "H3_CLOSED_CRITICAL_STREAM", "RFC 9114 section 6.2.1"),
            Pin(Http3Violation.Streams.QpackStreamReset(1L), "H3_CLOSED_CRITICAL_STREAM", "RFC 9204 section 4.2"),
            Pin(
                Http3Violation.Streams.ClosedCriticalStream(CriticalStreamType.CONTROL),
                "H3_CLOSED_CRITICAL_STREAM",
                "RFC 9114 section 6.2.1",
            ),
            Pin(
                Http3Violation.Streams.DuplicateCriticalStream(CriticalStreamType.CONTROL),
                "H3_STREAM_CREATION_ERROR",
                "RFC 9114 section 6.2.1",
            ),
            Pin(Http3Violation.Streams.PushStreamFromClient, "H3_STREAM_CREATION_ERROR", "RFC 9114 section 6.2.2"),
            Pin(Http3Violation.Ids.PushDisabled, "H3_ID_ERROR", "RFC 9114 section 4.6"),
            Pin(Http3Violation.Ids.PriorityUpdateIdInvalid(1L, 1L), "H3_ID_ERROR", "RFC 9218 section 7.2"),
            Pin(Http3Violation.Ids.MaxPushIdDecreased(1L, 1L), "H3_ID_ERROR", "RFC 9114 section 7.2.7"),
            Pin(Http3Violation.Ids.GoawayIncreased(1L, 1L), "H3_ID_ERROR", "RFC 9114 section 5.2"),
            Pin(Http3Violation.Ids.GoawayNotRequestStream(1L), "H3_ID_ERROR", "RFC 9114 section 7.2.6"),
            Pin(Http3Violation.Ids.CancelPushNotPromised(1L), "H3_ID_ERROR", "RFC 9114 section 7.2.3"),
            Pin(Http3Violation.Ids.CancelPushNotGranted(1L), "H3_ID_ERROR", "RFC 9114 section 7.2.3"),
            Pin(Http3Violation.Qpack.QpackDecompressionFailed(), "QPACK_DECOMPRESSION_FAILED", "RFC 9204 section 6"),
            Pin(Http3Violation.Qpack.QpackSetCapacityExceedsMax(1L), "QPACK_ENCODER_STREAM_ERROR", "RFC 9204 section 4.3.1"),
            Pin(Http3Violation.Qpack.QpackEncoderRelativeIndexMissing(1L), "QPACK_ENCODER_STREAM_ERROR", "RFC 9204 section 2.2.3"),
            Pin(Http3Violation.Qpack.QpackStaticNameIndexOutOfRange(1L), "QPACK_ENCODER_STREAM_ERROR", "RFC 9204 section 3.1"),
            Pin(Http3Violation.Qpack.QpackInsertExceedsCapacity(1.bytes, 1.bytes), "QPACK_ENCODER_STREAM_ERROR", "RFC 9204 section 3.2.2"),
            Pin(
                Http3Violation.Qpack.QpackInsertCountIncrementPastInserts(InsertCountDelta(1L)),
                "QPACK_DECODER_STREAM_ERROR",
                "RFC 9204 section 4.4.3",
            ),
            Pin(
                Http3Violation.Qpack.QpackSectionAckWithoutOutstanding(Http3StreamId(0L)),
                "QPACK_DECODER_STREAM_ERROR",
                "RFC 9204 section 4.4.1",
            ),
            Pin(Http3Violation.Qpack.MalformedQpackInstruction(QpackStream.ENCODER), "QPACK_ENCODER_STREAM_ERROR", "RFC 9204 section 4.3"),
            Pin(Http3Violation.Qpack.QpackInstructionTruncated(QpackStream.ENCODER), "H3_CLOSED_CRITICAL_STREAM", "RFC 9204 section 4.2"),
            Pin(
                Http3Violation.Qpack.QpackInstructionOverReadBound(QpackStream.ENCODER, 1.bytes, 1.bytes),
                "QPACK_ENCODER_STREAM_ERROR",
                "RFC 9204 section 7.4",
            ),
            Pin(Http3Violation.Qpack.QpackBlockedStreamsExceeded(1L), "QPACK_DECOMPRESSION_FAILED", "RFC 9204 section 2.1.2"),
            Pin(Http3Violation.Abuse.FrameOverReadBound(1.bytes, 1.bytes), "H3_EXCESSIVE_LOAD", "RFC 9114 section 10.5"),
            Pin(Http3Violation.Abuse.NothingButIgnored(1.bytes), "H3_EXCESSIVE_LOAD", "RFC 9114 section 10.5"),
            Pin(Http3Violation.Abuse.TooManyStreamsGivenUp(1), "H3_EXCESSIVE_LOAD", "RFC 9114 section 10.5"),
            Pin(Http3Violation.Abuse.TooManyCancellationsOwed(1), "H3_EXCESSIVE_LOAD", "RFC 9114 section 10.5"),
            Pin(
                Http3Violation.WebTransportH3.WebTransportEnabledOutOfRange(1L),
                "H3_SETTINGS_ERROR",
                "draft-ietf-webtrans-http3-17 section 3.1",
            ),
            Pin(
                Http3Violation.WebTransportH3.WebTransportCloseCapsuleTooShort,
                "H3_MESSAGE_ERROR",
                "draft-ietf-webtrans-http3-17 section 6",
            ),
            Pin(
                Http3Violation.WebTransportH3.WebTransportCloseReasonNotUtf8(),
                "H3_MESSAGE_ERROR",
                "draft-ietf-webtrans-http3-17 section 6",
            ),
            Pin(
                Http3Violation.WebTransportH3.WebTransportCloseReasonTooLong(1.bytes),
                "H3_MESSAGE_ERROR",
                "draft-ietf-webtrans-http3-17 section 6",
            ),
            Pin(
                Http3Violation.WebTransportH3.WebTransportDrainNotEmpty(1.bytes),
                "H3_MESSAGE_ERROR",
                "RFC 9297 section 3.3",
            ),
            Pin(
                Http3Violation.WebTransportH3.WebTransportCapsuleProhibited(1L),
                "H3_MESSAGE_ERROR",
                "draft-ietf-webtrans-http3-17 section 5.4",
            ),
            Pin(
                Http3Violation.WebTransportH3.WebTransportBytesAfterClose,
                "H3_MESSAGE_ERROR",
                "draft-ietf-webtrans-http3-17 section 6",
            ),
            Pin(
                Http3Violation.WebTransportH3.WebTransportCapsuleTruncated(1.bytes),
                "H3_MESSAGE_ERROR",
                "RFC 9297 section 3.3",
            ),
            Pin(
                Http3Violation.WebTransportH3.WebTransportStreamSignalOutOfPlace,
                "H3_FRAME_UNEXPECTED",
                "draft-ietf-webtrans-http3-17 section 4.3",
            ),
            Pin(Http3Violation.WebTransportH3.WebTransportSessionIdInvalid(1L), "H3_ID_ERROR", "draft-ietf-webtrans-http3-17 section 4"),
            Pin(Http3Violation.WebTransportH3.ServerBidiStreamNotWebTransport(1L), "H3_STREAM_CREATION_ERROR", "RFC 9114 section 6.1"),
            Pin(Http3Violation.UdpTunnelH3.UdpTunnelContextIdCut, "H3_DATAGRAM_ERROR", "RFC 9298 section 5"),
            Pin(Http3Violation.UdpTunnelH3.UdpTunnelPayloadTooLong(1.bytes), "H3_DATAGRAM_ERROR", "RFC 9298 section 5"),
            Pin(Http3Violation.UdpTunnelH3.UdpTunnelCapsuleTruncated(1.bytes), "H3_MESSAGE_ERROR", "RFC 9297 section 3.3"),
            Pin(Http3Violation.UdpTunnelH3.UdpRelayContextZero, "H3_DATAGRAM_ERROR", "$LISTEN section 3"),
            Pin(Http3Violation.UdpTunnelH3.UdpRelayNoAddress, "H3_DATAGRAM_ERROR", "$LISTEN section 4"),
            Pin(
                Http3Violation.UdpTunnelH3.UdpRelayCapsuleMalformed(UdpRelayCapsuleFault.Repeated),
                "H3_MESSAGE_ERROR",
                "$LISTEN section 3",
            ),
            Pin(Http3Violation.UdpTunnelH3.UdpRelayAnswersUnread(64), "H3_EXCESSIVE_LOAD", "$LISTEN section 9"),
            Pin(Http3Violation.Datagram.DatagramTooShort, "H3_DATAGRAM_ERROR", "RFC 9297 section 2.1"),
            Pin(Http3Violation.Datagram.DatagramQuarterIdTooLarge(1L), "H3_DATAGRAM_ERROR", "RFC 9297 section 2.1"),
            Pin(Http3Violation.Datagram.DatagramSettingOutOfRange(1L), "H3_SETTINGS_ERROR", "RFC 9297 section 2.1.1"),
            Pin(Http3Violation.StreamResetByPeer(1L), "H3_GENERAL_PROTOCOL_ERROR", "RFC 9114 section 4.1.1"),
            Pin(Http3Violation.PeerStreamDeadlineExpired(Http3StreamId(0L), 1.seconds), "H3_REQUEST_CANCELLED", "RFC 9114 section 4.1.1"),
            Pin(Http3Violation.QpackPumpDeadlineExpired(QpackStream.ENCODER), "QPACK_ENCODER_STREAM_ERROR", "RFC 9204 section 4.2"),
            Pin(Http3Violation.ConnectionClosedBeforeSettings, "H3_GENERAL_PROTOCOL_ERROR", "RFC 9114 section 6.2.1"),
            Pin(Http3Violation.ControlStreamError(), "H3_GENERAL_PROTOCOL_ERROR", "RFC 9114 section 6.2.1"),
        )

    /** Rules whose code or place depends on what they carry: the stream they name, the pseudo-header. Each variant is pinned too. */
    private val variantPins: List<Pin> = variantPinList()

    private fun variantPinList(): List<Pin> =
        listOf(
            Pin(Http3Violation.PseudoHeaders.MissingPseudoHeader(":authority"), "H3_MESSAGE_ERROR", "RFC 9114 section 4.4"),
            Pin(Http3Violation.PseudoHeaders.MissingPseudoHeader(":path"), "H3_MESSAGE_ERROR", "RFC 9114 section 4.3.1"),
            Pin(Http3Violation.PseudoHeaders.DuplicatePseudoHeader(":status"), "H3_MESSAGE_ERROR", "RFC 9114 section 4.3.2"),
            Pin(Http3Violation.PseudoHeaders.DuplicatePseudoHeader(":path"), "H3_MESSAGE_ERROR", "RFC 9114 section 4.3.1"),
            Pin(
                Http3Violation.Streams.ClosedCriticalStream(CriticalStreamType.QPACK_ENCODER),
                "H3_CLOSED_CRITICAL_STREAM",
                "RFC 9204 section 4.2",
            ),
            Pin(
                Http3Violation.Streams.ClosedCriticalStream(CriticalStreamType.QPACK_DECODER),
                "H3_CLOSED_CRITICAL_STREAM",
                "RFC 9204 section 4.2",
            ),
            Pin(
                Http3Violation.Streams.DuplicateCriticalStream(CriticalStreamType.QPACK_ENCODER),
                "H3_STREAM_CREATION_ERROR",
                "RFC 9204 section 4.2",
            ),
            Pin(
                Http3Violation.Streams.DuplicateCriticalStream(CriticalStreamType.QPACK_DECODER),
                "H3_STREAM_CREATION_ERROR",
                "RFC 9204 section 4.2",
            ),
            Pin(
                Http3Violation.Qpack.QpackInstructionOverReadBound(QpackStream.DECODER, 1.bytes, 1.bytes),
                "QPACK_DECODER_STREAM_ERROR",
                "RFC 9204 section 7.4",
            ),
            Pin(Http3Violation.Qpack.MalformedQpackInstruction(QpackStream.DECODER), "QPACK_DECODER_STREAM_ERROR", "RFC 9204 section 4.4"),
            Pin(Http3Violation.Qpack.QpackInstructionTruncated(QpackStream.DECODER), "H3_CLOSED_CRITICAL_STREAM", "RFC 9204 section 4.2"),
            Pin(Http3Violation.QpackPumpDeadlineExpired(QpackStream.DECODER), "QPACK_DECODER_STREAM_ERROR", "RFC 9204 section 4.2"),
        )

    private val rules: List<Http3Violation> = pins.map { it.rule }

    /** The number of rules `pathOf` names: raised with it, so a rule that is in the `when` and not in [rules] is seen. */
    private val count = 87

    @Test
    fun everyRuleIsInTheListAndNamedOnce() {
        assertEquals(count, rules.size)
        assertEquals(count, rules.map { pathOf(it) }.toSet().size)
    }

    @Test
    fun everyRuleHasANamedCodeAndAPlaceThatExistsInItsDocument() {
        for (rule in rules) {
            val path = pathOf(rule)
            assertEquals(path, rule.path, "the path is the one written out")
            assertTrue(rule.code !is H3Code.Unknown, "$path: the code is one the RFCs name, not ${rule.code}")
            assertTrue(rule.code.name != "RAW" && rule.code.name != "UNKNOWN", "$path: the code is named")
            assertEquals(rule.code.wire, rule.errorCode, "$path: errorCode is the number of the code")
            assertEquals(emptyList(), RfcSections.problems(rule.spec.text), "$path: ${rule.spec}")
        }
    }

    /** Every rule built a second time has the same path string, not one made at each construction (a concatenated path cost InvalidFieldValue 80 B of 104). */
    @Test
    fun aRulesPathIsOneStringAndNotMadeAtEachConstruction() {
        val again = pinList() + variantPinList()
        for ((first, second) in (pins + variantPins).zip(again)) assertSame(first.rule.path, second.rule.path, first.rule.path)
    }

    @Test
    fun everyRulePutsTheCodeAndNamesThePlaceThePinsSay() {
        for (pin in pins + variantPins) {
            val path = pin.rule.path
            assertEquals(pin.code, pin.rule.code.name, "$path: the code")
            assertEquals(pin.section, pin.rule.spec.text, "$path: the place")
            assertEquals(emptyList(), RfcSections.problems(pin.section), "$path: ${pin.section}")
        }
    }

    @Test
    fun aRuleOfAGroupIsInThePathOfThatGroup() {
        for (rule in rules) {
            val group =
                when (rule) {
                    is Http3Violation.Frame -> "Frame"
                    is Http3Violation.Placement -> "Placement"
                    is Http3Violation.Settings -> "Settings"
                    is Http3Violation.Fields -> "Fields"
                    is Http3Violation.PseudoHeaders -> "PseudoHeaders"
                    is Http3Violation.Message -> "Message"
                    is Http3Violation.Streams -> "Streams"
                    is Http3Violation.Ids -> "Ids"
                    is Http3Violation.Qpack -> "Qpack"
                    is Http3Violation.Abuse -> "Abuse"
                    is Http3Violation.WebTransportH3 -> "WebTransportH3"
                    is Http3Violation.UdpTunnelH3 -> "UdpTunnelH3"
                    is Http3Violation.Datagram -> "Datagram"
                    is Http3Violation.StreamResetByPeer,
                    is Http3Violation.PeerStreamDeadlineExpired,
                    is Http3Violation.QpackPumpDeadlineExpired,
                    is Http3Violation.ConnectionClosedBeforeSettings,
                    is Http3Violation.ControlStreamError,
                    -> null
                }
            assertEquals(if (group == null) 2 else 3, rule.path.split('/').size, rule.path)
            if (group != null) assertEquals("Http3/$group/", rule.path.substringBeforeLast('/') + "/", rule.path)
        }
    }

    private val head = arrayOf(":method" to "GET", ":scheme" to "https", ":authority" to "h.test", ":path" to "/")

    private fun fields(vararg more: Pair<String, String>) = sectionOf((head + more).map { (n, v) -> QpackHeaderField(n, v) })

    private fun request(
        vararg more: Pair<String, String>,
        content: Int = -1,
    ): End.Violated? =
        try {
            val asked = Http3MessageRules.request(fields(*more))
            if (content >= 0) {
                val bound = (asked as Http3MessageRules.Request.Plain).bound
                bound.accept(content)
                bound.end()
            }
            null
        } catch (e: Http3StreamException) {
            e.violation
        }

    private fun status(value: String?): End.Violated? =
        try {
            val one = if (value == null) emptyList() else listOf(QpackHeaderField(":status", value))
            Http3MessageRules.status(sectionOf(one + QpackHeaderField("x", "1")))
            null
        } catch (e: Http3StreamException) {
            e.violation
        }

    /** A request whose fields are exactly [all]: the host is named, or not, as the row says. */
    private fun requestOf(vararg all: Pair<String, String>): End.Violated? =
        try {
            Http3MessageRules.request(sectionOf(all.map { (n, v) -> QpackHeaderField(n, v) }))
            null
        } catch (e: Http3StreamException) {
            e.violation
        }

    private val method = ":method" to "GET"
    private val scheme = ":scheme" to "https"
    private val path = ":path" to "/"

    @Test
    fun theSameMistakeIsTheSameKindAsInTheOtherVersions() {
        val failures =
            BadMessageRows.failures(Wire.Http3) { row ->
                when (row.id) {
                    "contentLengthNotANumber" -> request("content-length" to "abc")
                    "contentLengthNegative" -> request("content-length" to "-1")
                    "contentLengthTwiceDiffering" -> request("content-length" to "5", "content-length" to "6")
                    "contentLengthDisagrees" -> request("content-length" to "5", content = 4)
                    "statusMissing" -> status(null)
                    "statusNotANumber" -> status("2OO")
                    "statusOutOfRange" -> status("600")
                    "hostMissing" -> requestOf(method, scheme, path)
                    "hostInvalid" -> requestOf(method, scheme, path, "host" to "user@h")
                    "hostTwice" -> request("host" to "a", "host" to "b")
                    "hostEmpty" -> requestOf(method, scheme, path, "host" to "")
                    "hostPortOnly" -> requestOf(method, scheme, path, "host" to ":8080")
                    "authorityEmpty" -> requestOf(method, scheme, path, ":authority" to "")
                    "authorityPortOnly" -> requestOf(method, scheme, path, ":authority" to ":8080")
                    "authorityInvalid" -> requestOf(method, scheme, path, ":authority" to "user@h")
                    "hostDiffersFromAuthority" -> request("host" to "g")
                    "fieldNameWithASpace" -> request("x y" to "1")
                    "fieldValueWithNul" -> request("x" to "a\u0000b")
                    "upperCaseFieldName" -> request("X-Up" to "1")
                    "connectionSpecificField" -> request("keep-alive" to "1")
                    "pseudoFieldMissing" -> requestOf(scheme, ":authority" to "h", path)
                    "pseudoFieldTwice" -> request(":path" to "/")
                    "pseudoFieldAfterRegularField" -> requestOf(method, "x" to "1", scheme, ":authority" to "h", path)
                    "pseudoFieldUnknown" -> request(":nope" to "1")
                    else -> error("row ${row.id} runs in HTTP/3 but this test does not send it")
                }
            }
        assertEquals(emptyList(), failures)
    }

    @Suppress("unused")
    private val unused = 1.bytes to 1.seconds
}

private const val LISTEN = "draft-ietf-masque-connect-udp-listen-16"
