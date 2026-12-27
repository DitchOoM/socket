@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.X509PinFields
import com.ditchoom.quic.quiche.core.life.PeerKnown
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustFailure

/** Where this platform checks a run-to-completion client's server chain against a trust store, for [options]. */
internal expect fun platformChainTrust(options: QuicOptions): PlatformChainTrust

/** This platform's reader of the W3C `serverCertificateHashes` fields of a leaf whose hash already matched a pin. */
internal expect fun parsePinnedLeafFieldsHere(der: ReadBuffer): X509PinFields?

/**
 * Checks the server once the handshake completed and before the connection is handed over, with the 4.x engine's
 * semantics: the `serverCertificateHashes` leaf pin and its W3C constraints, then the platform store where it checks
 * after the handshake ([platformChainTrust]), then each `ServerCertVerifier`, on the caller's context.
 *
 * [readPeerCert] has quiche's snprintf contract for one certificate of the chain. A server that did not pass is closed
 * through [closeWith] as [CheckClose] says — with the TLS alert a refusal calls for, or as a handshake past its deadline
 * when the check outlasted [budget]; [closeWith] raises the connection's own end for a refusal or the bound, and the
 * failure itself is thrown only where it does not.
 */
internal suspend fun verifyServerAfterHandshake(
    serverName: String,
    options: QuicOptions,
    resumption: QuicResumptionOutcome,
    bufferFactory: BufferFactory,
    budget: HandshakeBudget,
    readPeerCert: suspend (position: PeerCertPosition, der: PlatformBuffer, capacity: Int) -> Int,
    closeWith: suspend (CheckClose) -> Unit,
) {
    try {
        verifyServerCertificateHashes(
            options.serverCertificateHashes,
            bufferFactory,
            readPeerCertDer = { der, capacity -> readPeerCert(PeerCertPosition.Leaf, der, capacity) },
            closeConnection = CLOSED_BELOW,
            parseLeafFields = ::parsePinnedLeafFieldsHere,
            now = budget.clocks.wall.now(),
        )
        verifyServerCertificateChain(
            serverName,
            resumption,
            platformChainTrust(options),
            options.serverCertVerifiers,
            bufferFactory,
            readChainDer = { index, der, capacity -> readPeerCert(PeerCertPosition.InChain(index), der, capacity) },
            closeConnection = CLOSED_BELOW,
            now = budget.clocks.wall.now(),
            budget = budget,
        )
    } catch (refused: Throwable) {
        closeWith(checkCloseOf(refused))
        throw refused
    }
}

/** What a passed check says of the server: known only where [options] asked for one, by the chain, a pinned leaf or a verifier. */
internal fun knownByCheck(options: QuicOptions): PeerKnown =
    if (resolveVerifyPeer(options) || options.serverCertificateHashes.isNotEmpty() || options.serverCertVerifiers.isNotEmpty()) {
        PeerKnown.ServerChecked
    } else {
        PeerKnown.NotChecked
    }

/** How a client ends a server that did not pass its check. */
internal sealed interface CheckClose {
    /** The check refused the server, for [refusal]: the connection ends with it, and the server is told its TLS alert. */
    class Refused(
        val refusal: TrustFailure,
    ) : CheckClose

    /** The check outlasted the handshake's budget: the handshake ends past its deadline. */
    data object Overdue : CheckClose

    /** The check did not finish, cancelled or failed itself: nothing is known against the server, so no error is sent. */
    data object Abandoned : CheckClose
}

/** The close [refused] calls for, the check's own verdict: its refusal with the reason it gave, its bound, or neither. */
internal fun checkCloseOf(refused: Throwable): CheckClose =
    when (refused) {
        is ServerCheckOutlastedHandshake -> CheckClose.Overdue
        is TransportException ->
            when (val failure = refused.failure) {
                is TransportFailure.Tls.CertificateHashPinning -> CheckClose.Refused(TrustFailure.Pin(failure.failure))
                is TransportFailure.Tls.ServerCertificateRejected -> CheckClose.Refused(TrustFailure.Chain(failure.rejection))
                else -> CheckClose.Abandoned
            }
        else -> CheckClose.Abandoned
    }

/** The verifications' own close is not used: [verifyServerAfterHandshake] closes as the failure calls for. */
private val CLOSED_BELOW: suspend () -> Unit = {}

/** The roots a client can check a server against here, beside the anchors it names. */
internal enum class RootsHere {
    /** The system's alone. */
    SystemOnly,

    /** The system's, or the Mozilla roots this library carries ([com.ditchoom.quic.trust.AppleTrustSource.BundledMozillaRoots]). */
    SystemOrBundled,
}

internal expect val rootsHere: RootsHere
