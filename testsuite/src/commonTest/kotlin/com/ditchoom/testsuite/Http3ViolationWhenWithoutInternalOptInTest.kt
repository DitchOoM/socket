package com.ditchoom.testsuite

import com.ditchoom.http.h3.Http3Violation
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A user of the library, which has not opted in to `InternalHttpApi` (this module opts in to `ExperimentalHttpApi` only), can write an
 * exhaustive `when` over every group of [Http3Violation] and over every rule of each group, with no `else`. A rule that is internal, or a
 * rule added to a group without a line here, does not compile.
 */
@Suppress("unused")
class Http3ViolationWhenWithoutInternalOptInTest {
    private fun group(v: Http3Violation): String =
        when (v) {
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
            is Http3Violation.StreamResetByPeer -> "none"
            is Http3Violation.PeerStreamDeadlineExpired -> "none"
            is Http3Violation.QpackPumpDeadlineExpired -> "none"
            Http3Violation.ConnectionClosedBeforeSettings -> "none"
            is Http3Violation.ControlStreamError -> "none"
        }

    private fun frameRules(v: Http3Violation.Frame): Int =
        when (v) {
            is Http3Violation.Frame.MalformedFrame -> 0
            Http3Violation.Frame.FrameSizeExceedsAddressableRange -> 1
            is Http3Violation.Frame.FrameTruncatedAtEnd -> 2
            Http3Violation.Frame.VarIntTruncatedAtEnd -> 3
        }

    private fun placementRules(v: Http3Violation.Placement): Int =
        when (v) {
            is Http3Violation.Placement.ReservedHttp2Frame -> 0
            Http3Violation.Placement.SecondSettingsFrame -> 1
            Http3Violation.Placement.PriorityUpdateFromServer -> 2
            Http3Violation.Placement.MaxPushIdFromServer -> 3
            Http3Violation.Placement.PushPromiseOnControlStream -> 4
            is Http3Violation.Placement.UnexpectedFrame -> 5
        }

    private fun settingsRules(v: Http3Violation.Settings): Int =
        when (v) {
            is Http3Violation.Settings.ReservedHttp2Setting -> 0
            is Http3Violation.Settings.DuplicateSetting -> 1
            is Http3Violation.Settings.FirstControlFrameNotSettings -> 2
        }

    private fun fieldsRules(v: Http3Violation.Fields): Int =
        when (v) {
            is Http3Violation.Fields.FieldNameNotLowercase -> 0
            is Http3Violation.Fields.InvalidFieldName -> 1
            is Http3Violation.Fields.InvalidFieldValue -> 2
            is Http3Violation.Fields.ConnectionSpecificField -> 3
            is Http3Violation.Fields.FieldSectionTooLarge -> 4
            is Http3Violation.Fields.FieldSectionExceedsPeerLimit -> 5
            is Http3Violation.Fields.TooManyFields -> 6
        }

    private fun pseudoHeadersRules(v: Http3Violation.PseudoHeaders): Int =
        when (v) {
            is Http3Violation.PseudoHeaders.MissingPseudoHeader -> 0
            Http3Violation.PseudoHeaders.MissingAuthority -> 1
            is Http3Violation.PseudoHeaders.InvalidAuthority -> 2
            is Http3Violation.PseudoHeaders.EmptyPseudoHeader -> 3
            is Http3Violation.PseudoHeaders.DuplicatePseudoHeader -> 4
            is Http3Violation.PseudoHeaders.PseudoHeaderAfterRegularField -> 5
            is Http3Violation.PseudoHeaders.UnexpectedPseudoHeader -> 6
            Http3Violation.PseudoHeaders.StatusPseudoHeaderMissing -> 7
            is Http3Violation.PseudoHeaders.StatusNotNumeric -> 8
            Http3Violation.PseudoHeaders.SecondHost -> 9
            Http3Violation.PseudoHeaders.HostNotAuthority -> 10
        }

    private fun messageRules(v: Http3Violation.Message): Int =
        when (v) {
            is Http3Violation.Message.StreamEndedBeforeHeaders -> 0
            is Http3Violation.Message.InvalidContentLength -> 1
            is Http3Violation.Message.ContentLengthMismatch -> 2
        }

    private fun streamsRules(v: Http3Violation.Streams): Int =
        when (v) {
            Http3Violation.Streams.ControlStreamEndedBeforeSettings -> 0
            is Http3Violation.Streams.QpackStreamReset -> 1
            is Http3Violation.Streams.ClosedCriticalStream -> 2
            is Http3Violation.Streams.DuplicateCriticalStream -> 3
            Http3Violation.Streams.PushStreamFromClient -> 4
        }

    private fun idsRules(v: Http3Violation.Ids): Int =
        when (v) {
            Http3Violation.Ids.PushDisabled -> 0
            is Http3Violation.Ids.PriorityUpdateIdInvalid -> 1
            is Http3Violation.Ids.MaxPushIdDecreased -> 2
            is Http3Violation.Ids.GoawayNotRequestStream -> 98
            is Http3Violation.Ids.GoawayIncreased -> 3
            is Http3Violation.Ids.CancelPushNotPromised -> 4
            is Http3Violation.Ids.CancelPushNotGranted -> 5
        }

    private fun qpackRules(v: Http3Violation.Qpack): Int =
        when (v) {
            is Http3Violation.Qpack.QpackDecompressionFailed -> 0
            is Http3Violation.Qpack.QpackSetCapacityExceedsMax -> 1
            is Http3Violation.Qpack.QpackEncoderRelativeIndexMissing -> 2
            is Http3Violation.Qpack.QpackStaticNameIndexOutOfRange -> 3
            is Http3Violation.Qpack.QpackInsertExceedsCapacity -> 4
            is Http3Violation.Qpack.QpackInsertCountIncrementPastInserts -> 5
            is Http3Violation.Qpack.QpackSectionAckWithoutOutstanding -> 6
            is Http3Violation.Qpack.MalformedQpackInstruction -> 7
            is Http3Violation.Qpack.QpackInstructionOverReadBound -> 99
            is Http3Violation.Qpack.QpackInstructionTruncated -> 8
            is Http3Violation.Qpack.QpackBlockedStreamsExceeded -> 9
        }

    private fun abuseRules(v: Http3Violation.Abuse): Int =
        when (v) {
            is Http3Violation.Abuse.FrameOverReadBound -> 0
            is Http3Violation.Abuse.NothingButIgnored -> 1
            is Http3Violation.Abuse.TooManyStreamsGivenUp -> 2
            is Http3Violation.Abuse.TooManyCancellationsOwed -> 3
        }

    private fun webTransportH3Rules(v: Http3Violation.WebTransportH3): Int =
        when (v) {
            is Http3Violation.WebTransportH3.WebTransportEnabledOutOfRange -> 0
            Http3Violation.WebTransportH3.WebTransportCloseCapsuleTooShort -> 1
            is Http3Violation.WebTransportH3.WebTransportCloseReasonNotUtf8 -> 2
            Http3Violation.WebTransportH3.WebTransportStreamSignalOutOfPlace -> 3
            is Http3Violation.WebTransportH3.WebTransportSessionIdInvalid -> 4
            is Http3Violation.WebTransportH3.ServerBidiStreamNotWebTransport -> 5
            is Http3Violation.WebTransportH3.WebTransportCloseReasonTooLong -> 6
            is Http3Violation.WebTransportH3.WebTransportDrainNotEmpty -> 7
            is Http3Violation.WebTransportH3.WebTransportCapsuleProhibited -> 8
            Http3Violation.WebTransportH3.WebTransportBytesAfterClose -> 9
            is Http3Violation.WebTransportH3.WebTransportCapsuleTruncated -> 10
        }

    private fun udpTunnelH3Rules(v: Http3Violation.UdpTunnelH3): Int =
        when (v) {
            Http3Violation.UdpTunnelH3.UdpTunnelContextIdCut -> 0
            is Http3Violation.UdpTunnelH3.UdpTunnelPayloadTooLong -> 1
            is Http3Violation.UdpTunnelH3.UdpTunnelCapsuleTruncated -> 2
            Http3Violation.UdpTunnelH3.UdpRelayContextZero -> 3
            Http3Violation.UdpTunnelH3.UdpRelayNoAddress -> 4
            is Http3Violation.UdpTunnelH3.UdpRelayCapsuleMalformed -> 5
            is Http3Violation.UdpTunnelH3.UdpRelayAnswersUnread -> 6
        }

    private fun datagramRules(v: Http3Violation.Datagram): Int =
        when (v) {
            Http3Violation.Datagram.DatagramTooShort -> 0
            is Http3Violation.Datagram.DatagramQuarterIdTooLarge -> 1
            is Http3Violation.Datagram.DatagramSettingOutOfRange -> 2
        }

    @Test
    fun everyGroupAndEveryRuleIsNamedWithoutAnElse() {
        assertEquals("Fields", group(Http3Violation.Fields.FieldNameNotLowercase("x")))
        assertEquals("PseudoHeaders", group(Http3Violation.PseudoHeaders.MissingAuthority))
        assertEquals(0, fieldsRules(Http3Violation.Fields.FieldNameNotLowercase("x")))
    }
}
