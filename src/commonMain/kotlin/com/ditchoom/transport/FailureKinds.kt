package com.ditchoom.transport

import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.UserAction

/** What a person must change so that this is allowed: a switch of this app where there is one. */
internal val NetworkAccess.action: UserAction
    get() =
        when (this) {
            NetworkAccess.LocalNetwork -> UserAction.AllowLocalNetwork
            NetworkAccess.CellularData -> UserAction.AllowCellular
            NetworkAccess.WifiData -> UserAction.AllowWifi
            NetworkAccess.SystemPolicy, NetworkAccess.RoutePolicy -> UserAction.ChangeSystemPolicy
        }

internal val ResolveFailure.kind: FailureKind
    get() =
        when (this) {
            ResolveFailure.NoNetwork -> FailureKind.offline
            // As many lookups as run at once were waiting: ours are full, not the network's.
            ResolveFailure.NotAsked -> FailureKind.busy
            ResolveFailure.Unsupported -> FailureKind.wrongCall
            // No resolver says whether the name is wrong or its lookup failed.
            ResolveFailure.NotFound, ResolveFailure.Unexplained, ResolveFailure.TimedOut, is ResolveFailure.Os -> FailureKind.noConnection
        }

internal val NetworkRefusal.kind: FailureKind
    get() =
        when (this) {
            NetworkRefusal.NoneIsHere, NetworkRefusal.BesideVpn -> FailureKind.offline
            NetworkRefusal.KindUntold, NetworkRefusal.NameUntold, NetworkRefusal.CannotChoose, NetworkRefusal.NotPermitted ->
                FailureKind.wrongCall
        }

internal val DialRefusal.kind: FailureKind
    get() =
        when (this) {
            is DialRefusal.NotPublic, DialRefusal.CloudInternal, is DialRefusal.Stated -> FailureKind.declined
            is DialRefusal.CheckThrew -> FailureKind.unexpected
            is DialRefusal.TranslationUnknown -> why.kind
        }

internal val TlsSetupStep.kind: FailureKind
    get() =
        when (this) {
            // Every thread is held by a trust check whose caller left: threads come back as those checks end.
            TlsSetupStep.HandshakeThread -> FailureKind.busy
            TlsSetupStep.MinimumVersion, TlsSetupStep.ClientTrustStore -> FailureKind.wrongCall
            TlsSetupStep.ServerMethod, TlsSetupStep.ClientMethod, TlsSetupStep.Context, TlsSetupStep.SslObject, TlsSetupStep.AlpnOffer,
            TlsSetupStep.SocketAttach, TlsSetupStep.HostnameVerification,
            -> FailureKind.unexpected
        }

/**
 * What a peer that ended a handshake with the QUIC transport error [code] (RFC 9000 section 20.1) says: that it is full, that it is broken, that
 * WE broke a rule, or no. It closed without an error, or its application did and the code does not say why (section 10.2.3: a server that is
 * going away does so): no connection, and nobody knows more; so is a token it does not know any more. A TLS alert (`0x0100` to `0x01ff`) says what it says over TCP.
 */
internal fun quicTransportErrorKind(code: Long): FailureKind =
    when (code) {
        INTERNAL_ERROR -> FailureKind.peerBroken
        CONNECTION_REFUSED -> FailureKind.busy
        in FLOW_CONTROL_ERROR..PROTOCOL_VIOLATION, CRYPTO_BUFFER_EXCEEDED, KEY_UPDATE_ERROR -> FailureKind.unexpected
        NO_ERROR, INVALID_TOKEN, APPLICATION_ERROR, AEAD_LIMIT_REACHED, NO_VIABLE_PATH -> FailureKind.noConnection
        in CRYPTO_ERRORS -> TlsAlert((code - CRYPTO_ERRORS.first).toInt()).kindIn(TlsIoPhase.Handshake)
        else -> FailureKind.declined
    }

private const val NO_ERROR = 0x0L
private const val INTERNAL_ERROR = 0x1L
private const val CONNECTION_REFUSED = 0x2L
private const val FLOW_CONTROL_ERROR = 0x3L
private const val PROTOCOL_VIOLATION = 0xaL
private const val INVALID_TOKEN = 0xbL
private const val APPLICATION_ERROR = 0xcL
private const val CRYPTO_BUFFER_EXCEEDED = 0xdL
private const val KEY_UPDATE_ERROR = 0xeL
private const val AEAD_LIMIT_REACHED = 0xfL
private const val NO_VIABLE_PATH = 0x10L
private val CRYPTO_ERRORS = 0x100L..0x1ffL
