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
        TLS_UNNAMED -> "TlsLoss.Unnamed"
        in TLS_ALERTS -> "TLS alert ${tlsAlertLabel(id and 0xFF)}"
        else -> "a loss this version has no name for (0x${id.toUInt().toString(16)})"
    }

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
