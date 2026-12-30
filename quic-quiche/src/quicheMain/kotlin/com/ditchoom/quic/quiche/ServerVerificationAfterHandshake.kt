@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.X509PinFields
import com.ditchoom.quic.quiche.core.life.PeerKnown
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.InsecureTlsApi
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustFailure

/** Where this platform checks a run-to-completion client's server chain against a trust store, for [options]. */
internal expect fun platformChainTrust(options: QuicClientOptions): PlatformChainTrust

/** This platform's reader of the W3C `serverCertificateHashes` fields of a leaf whose hash already matched a pin. */
internal expect fun parsePinnedLeafFieldsHere(der: ReadBuffer): X509PinFields?

/**
 * Checks the server once the handshake completed and before the connection is handed over, with the 4.x engine's
 * semantics: the `serverCertificateHashes` leaf pin and its W3C constraints, then the platform store where it checks
 * after the handshake ([platformChainTrust]), then each `ServerCertVerifier`, on the caller's context.
 *
 * All of them have to accept, and each refuses as itself. They are asked about one chain, the one the handshake copied: the leaf the pin is
 * compared with is the leaf the store judges.
 *
 * [readPeerCert] has quiche's snprintf contract for one certificate of the chain. A server that did not pass is closed
 * through [closeWith] as [CheckClose] says — with the TLS alert a refusal calls for, or as a handshake past its deadline
 * when the check outlasted [budget]; [closeWith] raises the connection's own end for a refusal or the bound, and the
 * failure itself is thrown only where it does not.
 */
internal suspend fun verifyServerAfterHandshake(
    serverName: String,
    options: QuicClientOptions,
    resumption: QuicResumptionOutcome,
    bufferFactory: BufferFactory,
    budget: HandshakeBudget,
    readPeerCert: suspend (position: PeerCertPosition, der: PlatformBuffer, capacity: Int) -> Int,
    chainTrust: PlatformChainTrust = platformChainTrust(options),
    closeWith: suspend (CheckClose) -> Unit,
) {
    try {
        verifyServerCertificateHashes(
            pinnedLeaves(options),
            bufferFactory,
            readPeerCertDer = { der, capacity -> readPeerCert(PeerCertPosition.Leaf, der, capacity) },
            closeConnection = CLOSED_BELOW,
            parseLeafFields = ::parsePinnedLeafFieldsHere,
            now = budget.clocks.wall.now(),
        )
        verifyServerCertificateChain(
            serverName,
            resumption,
            chainTrust,
            verifiersOf(options),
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
@OptIn(InsecureTlsApi::class)
internal fun knownByCheck(options: QuicClientOptions): PeerKnown =
    when (options.certificateCheck) {
        QuicCertificateCheck.Skipped -> PeerKnown.NotChecked
        is QuicCertificateCheck.Required, is QuicCertificateCheck.PinnedOnly, is QuicCertificateCheck.VerifiersOnly ->
            PeerKnown.ServerChecked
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
