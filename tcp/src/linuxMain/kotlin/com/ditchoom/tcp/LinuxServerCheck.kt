@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toHexString
import com.ditchoom.io.Begins
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.WorkEnd
import com.ditchoom.io.startOwed
import com.ditchoom.tcp.internal.seat.ioThreads
import com.ditchoom.tcp.linux.DITCHOOM_SHA256
import com.ditchoom.tcp.linux.SSL
import com.ditchoom.tcp.linux.SSL_AD_CERTIFICATE_UNKNOWN
import com.ditchoom.tcp.linux.SSL_SESSION
import com.ditchoom.tcp.linux.SSL_alert_from_verify_result
import com.ditchoom.tcp.linux.X509_V_OK
import com.ditchoom.tcp.linux.ditchoom_sha256
import com.ditchoom.tcp.linux.ssl_judge_chain
import com.ditchoom.tcp.linux.ssl_sent_by
import com.ditchoom.tcp.linux.ssl_sent_certificates
import com.ditchoom.tcp.linux.ssl_sent_count
import com.ditchoom.tcp.linux.ssl_sent_der
import com.ditchoom.tcp.linux.ssl_sent_length
import com.ditchoom.tcp.linux.ssl_sent_to_make
import com.ditchoom.tcp.linux.ssl_server_key_hash
import com.ditchoom.transport.CertificateHashPinningFailure
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.transport.tls.KeyPin
import com.ditchoom.transport.tls.KeyPins
import com.ditchoom.transport.tls.PeerCertificateChain
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import com.ditchoom.transport.tls.checkServerCertificatePinConstraints
import com.ditchoom.transport.tls.parsePinnedLeafFieldsDer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlin.time.Clock

/** What a [LinuxServerCheck] makes of a server. */
internal sealed interface ServerVerdict {
    /** There is nobody left to ask. */
    sealed interface Last : ServerVerdict

    data object Accepted : Last

    /** Refused for [failure]; the server is told [alert]. */
    class Refused(
        val failure: TransportFailure.Tls,
        val alert: Int = SSL_AD_CERTIFICATE_UNKNOWN,
    ) : Last

    /** All but the app's [verifiers] accepted it. */
    class UpToTheApp(
        private val verifiers: List<ServerCertVerifier>,
        private val chain: PeerCertificateChain,
    ) : ServerVerdict {
        /**
         * Asks the verifiers on a thread of [ioThreads]: neither a loop nor the caller's thread is held by one. A caller that leaves cancels the
         * one under way and does not wait for it, so one that blocks its thread goes on alone.
         */
        suspend fun ask(): Last {
            val answer = CompletableDeferred<Last>()
            val asking =
                CoroutineScope(ioThreads).startOwed(
                    begins = Begins.WhileActive,
                    work = { answer.complete(answered()).let { } },
                ) { how -> if (how != WorkEnd.Returned) answer.cancel() }
            try {
                return answer.await()
            } finally {
                asking.cancel()
            }
        }

        /** The first rejection, or [Accepted]. A verifier that throws has not said that it trusts the server. */
        private suspend fun answered(): Last {
            for (verifier in verifiers) {
                val said =
                    try {
                        verifier.verify(chain)
                    } catch (e: Throwable) {
                        ServerCertVerdict.Rejected("the verifier threw $e")
                    }
                when (said) {
                    ServerCertVerdict.Trusted -> Unit
                    is ServerCertVerdict.Rejected ->
                        return Refused(
                            TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.RejectedByVerifier(said.reason)),
                        )
                }
            }
            return Accepted
        }
    }
}

/**
 * The whole of [check] for the client connections of one context: the chain by [roots], then the name, then the pins; what is left is up to the
 * app's verifiers. The library holds the handshake meanwhile, before this side makes its next flight: a server that any part refuses is told by
 * an alert and never sees the client's certificate.
 */
internal class LinuxServerCheck(
    private val check: CertificateCheck,
    private val roots: LinuxRoots,
    /** What tells the date a short-lived certificate and the app's verifiers are held to. */
    private val calendar: Clock,
) {
    /** Judges the server whose certificate holds [ssl]'s handshake, dialled as [name]. One call on [ssl] at a time, as any. */
    @OptIn(InsecureTlsApi::class)
    fun judge(
        ssl: CPointer<SSL>,
        name: String,
    ): ServerVerdict {
        val sent =
            ssl_sent_by(ssl)
                ?: return ServerVerdict.Refused(
                    TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.NoPeerCertificate),
                )
        val refused =
            when (check) {
                is CertificateCheck.Required -> byItsChain(check, ssl, name)
                is CertificateCheck.PinnedKey -> byItsKey(check.pins, ssl)
                is CertificateCheck.ShortLivedCertificate -> byItsHash(check, sent)
                is CertificateCheck.VerifiersOnly, CertificateCheck.Skipped -> ServerVerdict.Accepted
            }
        val verifiers = check.verifiersToAsk()
        if (refused is ServerVerdict.Refused || verifiers.isEmpty()) return refused
        return ServerVerdict.UpToTheApp(
            verifiers,
            PeerCertificateChain(name, List(ssl_sent_count(sent)) { copyOf(sent, it) }, calendar.now()),
        )
    }

    /**
     * Whether a connection may offer [session], whose server shows no certificate again: the certificate that made it may have run out since, and
     * the server may have a new one to show.
     */
    fun stillAccepts(session: CPointer<SSL_SESSION>): Boolean {
        if (check !is CertificateCheck.ShortLivedCertificate) return true
        val sent = ssl_sent_to_make(session) ?: return false
        return byItsHash(check, sent) == ServerVerdict.Accepted
    }

    /** By the first of the [roots] that accepts the chain. When none does, the refusal of one that knew the root says more than that of one that did not. */
    private fun byItsChain(
        check: CertificateCheck.Required,
        ssl: CPointer<SSL>,
        name: String,
    ): ServerVerdict.Last =
        memScoped {
            val hashes = allocArray<UByteVar>(LONGEST_PATH * DITCHOOM_SHA256)
            val found = alloc<IntVar>()
            val refusals = ArrayList<Int>(roots.stores.size)
            for (store in roots.stores) {
                val eachIsARoot =
                    when (store.ends) {
                        RootStore.Ends.AtSelfSigned -> 0
                        RootStore.Ends.AtAnyOfThem -> 1
                    }
                val code = ssl_judge_chain(ssl, store.pointer, eachIsARoot, hashes, LONGEST_PATH, found.ptr)
                if (code != X509_V_OK) {
                    refusals += code
                    continue
                }
                return@memScoped when (val pins = check.pins) {
                    KeyPins.None -> ServerVerdict.Accepted
                    is KeyPins.AnyOf -> oneOf(pins, List(found.value) { KeyPin.ofDigest(hashAt((hashes + it * DITCHOOM_SHA256)!!)) })
                }
            }
            val code = refusals.firstOrNull { verdictOf(it.toLong()).fault != ChainFault.UntrustedIssuer } ?: refusals.last()
            val rejection =
                PeerCertificateRejection.ChainNotVerified(
                    serverName = name,
                    verdict = verdictOf(code.toLong()),
                    trustStore = roots.used,
                    chain = presentedChain(ssl),
                )
            ServerVerdict.Refused(
                TransportFailure.Tls.ServerCertificateRejected(rejection),
                alert = SSL_alert_from_verify_result(code.toLong()),
            )
        }

    /** The key of the server's own certificate alone: nothing vouches for the others that it sent. */
    private fun byItsKey(
        pins: KeyPins.AnyOf,
        ssl: CPointer<SSL>,
    ): ServerVerdict.Last =
        memScoped {
            val hash = allocArray<UByteVar>(DITCHOOM_SHA256)
            oneOf(pins, if (ssl_server_key_hash(ssl, hash) == 1) listOf(KeyPin.ofDigest(hashAt(hash))) else emptyList())
        }

    private fun oneOf(
        pins: KeyPins.AnyOf,
        keys: List<KeyPin>,
    ): ServerVerdict.Last =
        if (keys.any { it in pins.pins }) {
            ServerVerdict.Accepted
        } else {
            ServerVerdict.Refused(
                TransportFailure.Tls.KeyNotPinned(keys, pins.pins),
            )
        }

    private fun byItsHash(
        check: CertificateCheck.ShortLivedCertificate,
        sent: CPointer<ssl_sent_certificates>,
    ): ServerVerdict.Last {
        if (ssl_sent_count(sent) == 0) return refusedByHash(CertificateHashPinningFailure.NoPeerCertificate)
        val hash =
            memScoped {
                val out = allocArray<UByteVar>(DITCHOOM_SHA256)
                ditchoom_sha256(ssl_sent_der(sent, 0), ssl_sent_length(sent, 0), out)
                hashAt(out)
            }
        if (check.hashes.none { it.value.contentEquals(hash) }) {
            return refusedByHash(CertificateHashPinningFailure.HashMismatch(check.hashes.size, "sha-256:" + hash.toHexString()))
        }
        val fields =
            parsePinnedLeafFieldsDer(copyOf(sent, 0))
                ?: return refusedByHash(CertificateHashPinningFailure.CertificateParseFailed("its fields could not be read"))
        val broken = checkServerCertificatePinConstraints(fields, calendar.now()) ?: return ServerVerdict.Accepted
        return refusedByHash(broken)
    }

    private fun refusedByHash(why: CertificateHashPinningFailure) = ServerVerdict.Refused(TransportFailure.Tls.CertificateHashPinning(why))

    private companion object {
        /** The most certificates on a path: the library looks at 100 between the server's own and the root. */
        const val LONGEST_PATH = 102
    }
}

/** The verifiers this check asks. A session shows them no certificate, so what they are asked about is never resumed. */
@OptIn(InsecureTlsApi::class)
internal fun CertificateCheck.verifiersToAsk(): List<ServerCertVerifier> =
    when (this) {
        is CertificateCheck.Required -> verifiers
        is CertificateCheck.PinnedKey -> verifiers
        is CertificateCheck.ShortLivedCertificate -> verifiers
        is CertificateCheck.VerifiersOnly -> verifiers
        CertificateCheck.Skipped -> emptyList()
    }

/** The certificate at [index], as it was sent. */
private fun copyOf(
    sent: CPointer<ssl_sent_certificates>,
    index: Int,
): PlatformBuffer = copyOf(ssl_sent_der(sent, index)!!, ssl_sent_length(sent, index))

private fun hashAt(bytes: CPointer<UByteVar>): PlatformBuffer = copyOf(bytes, DITCHOOM_SHA256)

private fun copyOf(
    bytes: CPointer<UByteVar>,
    length: Int,
): PlatformBuffer {
    val copy = BufferFactory.managed().allocate(length.bytes)
    // per-byte: a hash, or a certificate that a full handshake hands to a verifier
    for (i in 0 until length) copy.writeByte(bytes[i].toByte()).let { }
    copy.resetForRead()
    return copy
}
