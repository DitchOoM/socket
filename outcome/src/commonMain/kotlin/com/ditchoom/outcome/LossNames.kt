package com.ditchoom.outcome

/**
 * What a [LossKind] of a protocol of ours prints: a value class holds no name, so every id this library gives out has its line here
 * (`scripts/LossKindNamesCheck.java` fails without it). An id of another library, or of a later version, says that in words.
 */
internal fun protocolLossName(id: Int): String =
    when (id) {
        0x9000_1 -> "QuicLoss.HandshakeTimeout"
        0x9000_2 -> "QuicLoss.LocalAddressGone"
        0x9000_3 -> "QuicLoss.NoUsablePath"
        0x9000_4 -> "QuicLoss.SocketFailed"
        0x9000_5 -> "QuicLoss.NoErrorRecorded"
        0x9000_6 -> "QuicLoss.AccessDenied"
        0x9000_7 -> "QuicLoss.ServerCertificateRefused"
        0x9000_8 -> "QuicLoss.EarlyDataRefused"
        0x9000_9 -> "QuicLoss.HandshakeSendRefused"
        0x9000_D -> "QuicLoss.LoopStopped"
        0x9000_E -> "QuicLoss.ServerClosedUnsettled"
        0x9000_F -> "QuicLoss.NeverSent"
        0x9001_0 -> "QuicLoss.ReadRefused"
        0x000F_0001 -> "FileLoss.ReadFailed"
        0x000F_0002 -> "FileLoss.WriteFailed"
        0x000F_0003 -> "FileLoss.CutShort"
        0x4831_0001 -> "H1Loss.Head"
        0x4831_0002 -> "H1Loss.Content"
        0x4831_0003 -> "H1Loss.Chunked"
        0x5753_0002 -> "WsLoss.HandshakeEnded"
        0x5753_0003 -> "WsLoss.CloseTimedOut"
        TLS_UNNAMED -> "TlsLoss.Unnamed"
        in TLS_ALERTS -> "TLS alert ${tlsAlertLabel(id and 0xFF)}"
        else -> "a loss this version has no name for (0x${id.toUInt().toString(16)})"
    }

/** What a [Limit] of a protocol of ours prints, as [protocolLossName]; one of another library, [prefixed]. */
internal fun protocolLimitName(id: Int): String =
    when (id) {
        0 -> "NoLimit"
        0x4854_0001 -> "HttpLimit.HeadBytes"
        0x4854_0002 -> "HttpLimit.FieldCount"
        0x4854_0003 -> "HttpLimit.ChunkLineBytes"
        0x4854_0004 -> "HttpLimit.InFlightRequests"
        0x4854_0005 -> "HttpLimit.RequestLineBytes"
        0x4854_0006 -> "HttpLimit.UnreadBodyBytes"
        0x4854_8006 -> "HttpLimit.SentHeadBytes"
        0x4832_0001 -> "H2Limit.ConcurrentStreams"
        0x4832_0002 -> "H2Limit.StreamWindow"
        0x4832_0003 -> "H2Limit.ConnectionWindow"
        0x4832_0004 -> "H2Limit.FrameSize"
        0x4832_0005 -> "H2Limit.HeaderTable"
        0x4832_0006 -> "H2Limit.RateBurst"
        0x4832_0007 -> "H2Limit.RateRefill"
        0x4832_0008 -> "H2Limit.Continuations"
        0x4832_0009 -> "H2Limit.OwedControl"
        0x4832_000A -> "H2Limit.MinDataFrame"
        else -> prefixed("Limit", id)
    }

/** What a [BusyKind] of a protocol of ours prints, as [protocolLossName]. */
internal fun protocolBusyName(id: Int): String =
    when (id) {
        0x4854_0001 -> "HttpBusy.Connections"
        0x4854_0002 -> "HttpBusy.Streams"
        else -> prefixed("BusyKind", id)
    }

/** What a [Feature] of a protocol of ours prints, as [protocolLossName]. */
internal fun protocolFeatureName(id: Int): String =
    when (id) {
        0x4854_0001 -> "HttpFeatures.ServerPush"
        0x5155_0001 -> "QuicFeatures.Datagrams"
        else -> prefixed("Feature", id)
    }

/**
 * An [id] with no name here, of a [type]: `Limit(2)` in this module's range, and for a protocol's own `Limit(MQ:2)`, the two letters that its prefix
 * spells (`0x4D51` is `MQ`) and the number below them. A prefix that is no two letters or digits prints as `Limit(0x1234:2)`.
 */
internal fun prefixed(
    type: String,
    id: Int,
): String {
    val prefix = id ushr 16
    if (prefix == 0) return "$type($id)"
    val high = prefix ushr 8
    val low = prefix and 0xFF
    val letters = high.isLetterOrDigitCode() && low.isLetterOrDigitCode()
    return "$type(${if (letters) "${high.toChar()}${low.toChar()}" else "0x${prefix.toString(16)}"}:${id and 0xFFFF})"
}

private fun Int.isLetterOrDigitCode(): Boolean = this in '0'.code..'9'.code || this in 'A'.code..'Z'.code || this in 'a'.code..'z'.code

/**
 * What a link lost for [why] is to the caller, with no failure behind it to say more: [FailureKind.NoConnection] unless the way it was lost says
 * more. A TLS alert on an open link is that too: everything was agreed already, and one about our certificate is told by who proved to have sent
 * it ([End.Lost.refusedForGood]).
 */
internal fun kindOf(why: LossKind): FailureKind =
    when (why.id) {
        LossKind.CallSilent.id -> FailureKind.tooSlow
        LossKind.MessageBoundary.id -> FailureKind.peerBroken
        0x9000_6 -> FailureKind.needsUser(UserAction.ChangeSystemPolicy)
        0x9000_7 -> FailureKind.notSecure
        0x9000_D, 0x9000_E -> FailureKind.stopped
        0x9001_0 -> FailureKind.unexpected
        in FILE_LOSSES -> FailureKind.unexpected
        else -> FailureKind.noConnection
    }

/** Whether a file's read or write is what ended (`FileLoss`). */
internal val LossKind.isOfAFile: Boolean get() = id in FILE_LOSSES

private val FILE_LOSSES = 0x000F_0001..0x000F_0003
private const val TLS_UNNAMED = 0x0010_0100
private val TLS_ALERTS = 0x0010_0000..0x0010_00FF

/** The name the RFCs give the alert [number]; the engines' own table (`TlsAlerts`) is held to be the same by its test. */
private fun tlsAlertLabel(number: Int): String =
    when (number) {
        0 -> "close_notify"
        10 -> "unexpected_message"
        20 -> "bad_record_mac"
        21 -> "decryption_failed"
        22 -> "record_overflow"
        30 -> "decompression_failure"
        40 -> "handshake_failure"
        41 -> "no_certificate"
        42 -> "bad_certificate"
        43 -> "unsupported_certificate"
        44 -> "certificate_revoked"
        45 -> "certificate_expired"
        46 -> "certificate_unknown"
        47 -> "illegal_parameter"
        48 -> "unknown_ca"
        49 -> "access_denied"
        50 -> "decode_error"
        51 -> "decrypt_error"
        60 -> "export_restriction"
        70 -> "protocol_version"
        71 -> "insufficient_security"
        80 -> "internal_error"
        86 -> "inappropriate_fallback"
        90 -> "user_canceled"
        100 -> "no_renegotiation"
        109 -> "missing_extension"
        110 -> "unsupported_extension"
        111 -> "certificate_unobtainable"
        112 -> "unrecognized_name"
        113 -> "bad_certificate_status_response"
        114 -> "bad_certificate_hash_value"
        115 -> "unknown_psk_identity"
        116 -> "certificate_required"
        120 -> "no_application_protocol"
        121 -> "ech_required"
        else -> "$number, which no RFC lists"
    }
