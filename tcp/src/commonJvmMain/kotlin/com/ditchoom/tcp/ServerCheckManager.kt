package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toHexString
import com.ditchoom.transport.CertificateHashPinningFailure
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.chainVerdictOf
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.transport.tls.KeyPin
import com.ditchoom.transport.tls.KeyPins
import com.ditchoom.transport.tls.PeerCertificateChain
import com.ditchoom.transport.tls.RefusedByCheck
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import com.ditchoom.transport.tls.checkServerCertificatePinConstraints
import com.ditchoom.transport.tls.checkedPath
import com.ditchoom.transport.tls.keyPin
import com.ditchoom.transport.tls.parsePinnedLeafFieldsJvm
import kotlinx.coroutines.runBlocking
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The whole of [check] as the trust manager of a client's context: the chain by one of [chains], in order, then the name, then the pins, then the
 * app's verifiers. All of it runs inside the handshake, on its own thread, before this side makes its next flight: a server that any part
 * refuses is told by an alert and never sees the client's certificate.
 */
internal class ServerCheckManager(
    private val check: CertificateCheck,
    private val chains: List<X509ExtendedTrustManager>,
    /** What tells the date a short-lived certificate and the app's verifiers are held to. */
    private val calendar: Clock,
) : X509ExtendedTrustManager() {
    @OptIn(InsecureTlsApi::class)
    override fun checkServerTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        engine: SSLEngine?,
    ) {
        if (chain.isNullOrEmpty()) throw CertificateException("the server's chain is empty")
        // The name the engine was made for: the dialled host's `certificateHost` (JvmTlsHandler.newClientEngine).
        val name = engine?.peerHost ?: throw CertificateException("the engine has no server name")
        val sent = Array(chain.size) { chain[it] }
        when (check) {
            is CertificateCheck.Required -> {
                val by = chainAcceptedBy(check, sent, authType, engine)
                when (val pins = check.pins) {
                    KeyPins.None -> Unit
                    is KeyPins.AnyOf ->
                        requirePinned(checkedPath(by, sent, authType.orEmpty(), name).map { it.keyPin() }, pins)
                }
                ask(check.verifiers, name, sent)
            }
            is CertificateCheck.PinnedKey -> {
                requireOwnCertificate(check, sent.first(), calendar.now())
                ask(check.verifiers, name, sent)
            }
            is CertificateCheck.ShortLivedCertificate -> {
                requireOwnCertificate(check, sent.first(), calendar.now())
                ask(check.verifiers, name, sent)
            }
            is CertificateCheck.VerifiersOnly -> ask(check.verifiers, name, sent)
            CertificateCheck.Skipped -> Unit
        }
    }

    /** The first of [chains] that accepts [sent]. When none does, the refusal of one that knew the root says more than that of one that did not. */
    private fun chainAcceptedBy(
        check: CertificateCheck.Required,
        sent: Array<X509Certificate>,
        authType: String?,
        engine: SSLEngine,
    ): X509ExtendedTrustManager {
        val refusals = mutableListOf<Exception>()
        for (manager in chains) {
            try {
                ChainReportingTrustManager(manager, check.hostname).checkServerTrusted(sent, authType, engine)
                return manager
            } catch (e: Exception) {
                refusals += e
            }
        }
        throw refusals.firstOrNull { chainVerdictOf(it).fault != ChainFault.UntrustedIssuer }
            ?: refusals.lastOrNull()
            ?: CertificateException("no trust manager to check the chain")
    }

    /** Asks each of [verifiers]; one that throws has not said that it trusts the server. */
    private fun ask(
        verifiers: List<ServerCertVerifier>,
        name: String,
        sent: Array<X509Certificate>,
    ) {
        if (verifiers.isEmpty()) return
        val now = calendar.now()
        for (verifier in verifiers) {
            val verdict =
                try {
                    // This thread is the handshake's own (JvmTlsHandler.handshake), and a caller that leaves interrupts it.
                    runBlocking { verifier.verify(PeerCertificateChain(name, sent.map { it.readOnlyDer() }, now)) }
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw CertificateException("interrupted while a verifier was asked", e)
                } catch (e: Throwable) {
                    ServerCertVerdict.Rejected("the verifier threw $e")
                }
            when (verdict) {
                ServerCertVerdict.Trusted -> Unit
                is ServerCertVerdict.Rejected ->
                    throw RefusedByCheck(
                        TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.RejectedByVerifier(verdict.reason)),
                    )
            }
        }
    }

    override fun checkServerTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        socket: Socket?,
    ): Unit = throw CertificateException(ENGINES_ONLY)

    override fun checkServerTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
    ): Unit = throw CertificateException(ENGINES_ONLY)

    override fun checkClientTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        socket: Socket?,
    ): Unit = throw CertificateException(ENGINES_ONLY)

    override fun checkClientTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        engine: SSLEngine?,
    ): Unit = throw CertificateException(ENGINES_ONLY)

    override fun checkClientTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
    ): Unit = throw CertificateException(ENGINES_ONLY)

    override fun getAcceptedIssuers(): Array<X509Certificate> = chains.flatMap { it.acceptedIssuers.asList() }.toTypedArray()

    private companion object {
        const val ENGINES_ONLY = "this trust manager judges the server of a client's SSLEngine"
    }
}

/**
 * Holds a server's own certificate [own] to a [check] that names it by its key or its hash; every other check has nothing to say of it alone. Asked in
 * the handshake, and again of a resumed session, whose certificate may have run out since.
 *
 * @throws RefusedByCheck when it is another one.
 */
@OptIn(InsecureTlsApi::class)
internal fun requireOwnCertificate(
    check: CertificateCheck,
    own: X509Certificate,
    now: Instant,
) {
    when (check) {
        is CertificateCheck.PinnedKey -> requirePinned(listOf(own.keyPin()), check.pins)
        is CertificateCheck.ShortLivedCertificate -> requireShortLived(own, check, now)
        is CertificateCheck.Required, is CertificateCheck.VerifiersOnly, CertificateCheck.Skipped -> Unit
    }
}

private fun requirePinned(
    keys: List<KeyPin>,
    pins: KeyPins.AnyOf,
) {
    if (keys.none { it in pins.pins }) throw RefusedByCheck(TransportFailure.Tls.KeyNotPinned(keys, pins.pins))
}

private fun requireShortLived(
    own: X509Certificate,
    check: CertificateCheck.ShortLivedCertificate,
    now: Instant,
) {
    val digest = BufferFactory.managed().wrap(MessageDigest.getInstance("SHA-256").digest(own.encoded))
    val failure =
        if (check.hashes.none { it.value.contentEquals(digest) }) {
            CertificateHashPinningFailure.HashMismatch(check.hashes.size, "sha-256:" + digest.toHexString())
        } else {
            when (val fields = parsePinnedLeafFieldsJvm(own.readOnlyDer())) {
                null -> CertificateHashPinningFailure.CertificateParseFailed("java.security read no fields")
                else -> checkServerCertificatePinConstraints(fields, now)
            }
        }
    if (failure != null) throw RefusedByCheck(TransportFailure.Tls.CertificateHashPinning(failure))
}

private fun X509Certificate.readOnlyDer() = BufferFactory.managed().wrap(encoded)
