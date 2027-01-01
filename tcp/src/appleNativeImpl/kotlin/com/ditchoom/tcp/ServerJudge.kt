package com.ditchoom.tcp

import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.NSDataBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.toHexString
import com.ditchoom.tcp.nwhelpers.ConnectionSecurityTlsChainAndName
import com.ditchoom.tcp.nwhelpers.ConnectionSecurityTlsChainOnly
import com.ditchoom.tcp.nwhelpers.ConnectionSecurityTlsJudged
import com.ditchoom.tcp.nwhelpers.ConnectionSecurityTlsUnchecked
import com.ditchoom.tcp.nwhelpers.nw_helper_key_sha256
import com.ditchoom.tcp.nwhelpers.nw_helper_sha256
import com.ditchoom.transport.CertificateHashPinningFailure
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.transport.tls.KeyPin
import com.ditchoom.transport.tls.KeyPins
import com.ditchoom.transport.tls.PeerCertificateChain
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import com.ditchoom.transport.tls.TrustedRoots
import com.ditchoom.transport.tls.checkServerCertificatePinConstraints
import com.ditchoom.transport.tls.parsePinnedLeafFieldsDer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import platform.Foundation.NSData
import kotlin.concurrent.AtomicReference
import kotlin.time.Clock

/**
 * The verdict of one connect on its server: the whole of a [CertificateCheck], after Security.framework said what it thinks of the chain and
 * before the client's next flight. So a server that any part refuses never sees the client's certificate.
 *
 * What needs no verifier of the app is settled on the queue that asks. The verifiers suspend, in a scope of this judge that holds no thread
 * of that queue, and [recess] ends them with the connect: whoever still waits for a verdict then is refused. Each question is answered once.
 */
internal class ServerJudge(
    private val check: CertificateCheck,
    private val anchors: TrustAnchors,
    private val serverName: String,
    private val calendar: Clock,
) {
    private val asking = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val last = AtomicReference<ChainCheck>(ChainCheck.NotRun)

    /** What the last server judged came to. Written before the handshake goes on, so read it when that has ended. */
    val said: ChainCheck get() = last.value

    /** [status], [sent] and [path] are the shim's `nw_helper_judge_t`; [answer] is called exactly once, from any thread. */
    fun judge(
        status: Int,
        sent: List<NSData>,
        path: List<NSData>,
        answer: (accepted: Boolean) -> Unit,
    ) {
        val soFar = withoutVerifiers(status, sent, path)
        val verifiers = verifiersOf(check)
        if (soFar !== ChainCheck.Trusted || verifiers.isEmpty()) {
            last.value = soFar
            answer(soFar === ChainCheck.Trusted)
            return
        }
        // Completed by a yes and cancelled by a no, or with its parent by the recess, whichever is first and that one alone.
        val verdict = Job(asking.coroutineContext[Job])
        verdict.invokeOnCompletion { no -> answer(no == null) }
        asking.launch {
            val asked = askedOf(verifiers, sent)
            last.value = asked
            if (asked === ChainCheck.Trusted) verdict.complete().let { } else verdict.cancel()
        }
    }

    /** The connect is over, however it went: nobody waits for a verdict any more. */
    fun recess() = asking.cancel()

    @OptIn(InsecureTlsApi::class)
    private fun withoutVerifiers(
        status: Int,
        sent: List<NSData>,
        path: List<NSData>,
    ): ChainCheck {
        if (status != 0) return ChainCheck.Refused(status, anchors.used)
        val own = sent.firstOrNull() ?: return NO_CERTIFICATE
        return when (check) {
            is CertificateCheck.Required ->
                when (val pins = check.pins) {
                    KeyPins.None -> ChainCheck.Trusted
                    is KeyPins.AnyOf -> pinned(path, pins)
                }
            is CertificateCheck.PinnedKey -> pinned(listOf(own), check.pins)
            is CertificateCheck.ShortLivedCertificate -> shortLived(own, check)
            is CertificateCheck.VerifiersOnly, CertificateCheck.Skipped -> ChainCheck.Trusted
        }
    }

    /** Asks each of [verifiers] about views of its own; one that throws has not said that it trusts the server. */
    private suspend fun askedOf(
        verifiers: List<ServerCertVerifier>,
        sent: List<NSData>,
    ): ChainCheck {
        val now = calendar.now()
        for (verifier in verifiers) {
            val verdict =
                try {
                    verifier.verify(PeerCertificateChain(serverName, sent.map { it.view() }, now))
                } catch (e: Throwable) {
                    ServerCertVerdict.Rejected("the verifier threw $e")
                }
            when (verdict) {
                ServerCertVerdict.Trusted -> Unit
                is ServerCertVerdict.Rejected ->
                    return ChainCheck.RefusedFor(
                        TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.RejectedByVerifier(verdict.reason)),
                    )
            }
        }
        return ChainCheck.Trusted
    }

    @OptIn(ExperimentalForeignApi::class, InternalSocketApi::class)
    private fun shortLived(
        own: NSData,
        check: CertificateCheck.ShortLivedCertificate,
    ): ChainCheck {
        val digest = nw_helper_sha256(own).view()
        val failure =
            if (check.hashes.none { it.value.contentEquals(digest) }) {
                CertificateHashPinningFailure.HashMismatch(check.hashes.size, "sha-256:" + digest.toHexString())
            } else {
                when (val fields = parsePinnedLeafFieldsDer(own.view())) {
                    null -> CertificateHashPinningFailure.CertificateParseFailed("its DER could not be walked")
                    else -> checkServerCertificatePinConstraints(fields, calendar.now())
                }
            }
        return if (failure == null) ChainCheck.Trusted else ChainCheck.RefusedFor(TransportFailure.Tls.CertificateHashPinning(failure))
    }

    companion object {
        /** What a server without a certificate is refused with: one that shows none proves nothing. */
        val NO_CERTIFICATE: ChainCheck.RefusedFor =
            ChainCheck.RefusedFor(TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.NoPeerCertificate))

        /** One of the keys of [certificates] has to be one of [pins]; a certificate whose key cannot be told for sure has none. */
        @OptIn(ExperimentalForeignApi::class, InternalSocketApi::class)
        private fun pinned(
            certificates: List<NSData>,
            pins: KeyPins.AnyOf,
        ): ChainCheck {
            val keys = certificates.mapNotNull { der -> nw_helper_key_sha256(der)?.let { KeyPin.ofDigest(it.view()) } }
            return if (keys.any { it in pins.pins }) {
                ChainCheck.Trusted
            } else {
                ChainCheck.RefusedFor(TransportFailure.Tls.KeyNotPinned(keys, pins.pins))
            }
        }

        private fun NSData.view(): ReadBuffer = NSDataBuffer(this, ByteOrder.BIG_ENDIAN)
    }
}

@OptIn(InsecureTlsApi::class)
private fun verifiersOf(check: CertificateCheck): List<ServerCertVerifier> =
    when (check) {
        is CertificateCheck.Required -> check.verifiers
        is CertificateCheck.PinnedKey -> check.verifiers
        is CertificateCheck.ShortLivedCertificate -> check.verifiers
        is CertificateCheck.VerifiersOnly -> check.verifiers
        CertificateCheck.Skipped -> emptyList()
    }

/** The shim's ConnectionSecurity constant for a connection that makes [check]. */
@OptIn(ExperimentalForeignApi::class, InsecureTlsApi::class)
internal fun connectionSecurity(check: CertificateCheck): Int =
    when (check) {
        CertificateCheck.Skipped -> ConnectionSecurityTlsUnchecked
        is CertificateCheck.Required ->
            when (check.hostname) {
                HostnameCheck.Required -> ConnectionSecurityTlsChainAndName
                HostnameCheck.Skipped -> ConnectionSecurityTlsChainOnly
            }
        is CertificateCheck.PinnedKey, is CertificateCheck.ShortLivedCertificate, is CertificateCheck.VerifiersOnly ->
            ConnectionSecurityTlsJudged
    }

/** Where the TLS sessions of a check are. */
internal enum class SessionsOf {
    /**
     * Security.framework's part ([connectionSecurity]) is the whole of the check, so its sessions lie with those of the connections that make the
     * same one: they were won under an equal check.
     */
    EqualChecks,

    /**
     * Nowhere: Network.framework keeps sessions by address and place, says of none under which check it was won, and does not ask again about
     * a resumed one. So this check is made in full each time.
     */
    Nobody,

    ;

    companion object {
        @OptIn(InsecureTlsApi::class)
        fun of(check: CertificateCheck): SessionsOf =
            when (check) {
                CertificateCheck.Skipped -> EqualChecks
                is CertificateCheck.Required ->
                    if (check.roots == TrustedRoots.System &&
                        check.pins == KeyPins.None &&
                        check.verifiers.isEmpty()
                    ) {
                        EqualChecks
                    } else {
                        Nobody
                    }
                is CertificateCheck.PinnedKey, is CertificateCheck.ShortLivedCertificate, is CertificateCheck.VerifiersOnly -> Nobody
            }
    }
}
