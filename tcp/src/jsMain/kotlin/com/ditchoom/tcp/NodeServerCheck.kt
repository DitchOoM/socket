@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.buffer.toHexString
import com.ditchoom.transport.CertificateHashPinningFailure
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.ChainVerdict
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.PresentedChain
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.requireCertificateNames
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.transport.tls.KeyPin
import com.ditchoom.transport.tls.KeyPins
import com.ditchoom.transport.tls.PeerCertificateChain
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TrustedRoots
import com.ditchoom.transport.tls.checkServerCertificatePinConstraints
import com.ditchoom.transport.tls.parsePinnedLeafFieldsDer
import kotlin.time.Clock
import kotlin.time.Instant

/** What a [NodeSocket] is dialled as. */
internal sealed interface NodeWire {
    data object Tcp : NodeWire

    /** TLS over TCP, the server held to [server]. */
    class Tls(
        val server: NodeServerCheck,
    ) : NodeWire
}

/** The options of a `tls.connect`: made by [NodeServerCheck.dial] alone, so none leaves the server's name to Node. */
internal external interface NodeTlsDial

/** What a [NodeServerCheck] makes of a server. */
internal sealed interface NodeVerdict {
    /** There is nobody left to ask. */
    sealed interface Last : NodeVerdict

    data object Accepted : Last

    class Refused(
        val failure: TransportFailure.Tls,
    ) : Last

    /** All but the app's [verifiers] accepted it. */
    class UpToTheApp(
        private val verifiers: List<ServerCertVerifier>,
        private val chain: PeerCertificateChain,
    ) : NodeVerdict {
        /** The first rejection, or [Accepted]. A verifier that throws has not said that it trusts the server. */
        suspend fun ask(): Last {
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
 * The whole of [check] for one connection to [host]. Node judges the chain, by the roots it is given; the name, the pins and the verifiers are
 * ours. Node's own check of the name is a function of the process that anything in it may replace (`tls.checkServerIdentity`), and it takes a
 * common name.
 *
 * Node finishes the handshake before anybody is asked. What needs no verifier is judged in the turn in which Node says that it is done, before
 * this side's last flight is written. A server refused in that turn is sent nothing more.
 *
 * Nothing is asked of a resumed session, which shows no certificate. It was made by a connection to the same host with an equal check
 * ([TlsPeer]), and kept only once that had passed ([NodeSessions]).
 */
internal class NodeServerCheck(
    private val check: CertificateCheck,
    private val host: Host,
    private val given: RootsGiven,
    private val sessions: NodeSessions,
    /** What tells the date a short-lived certificate and the app's verifiers are held to. */
    private val calendar: Clock,
) {
    /** Which roots a refusal by Node's own judge names. */
    val trustStore: TrustStoreUsed
        get() =
            if (check is CertificateCheck.Required) {
                when (check.roots) {
                    is TrustedRoots.Only -> TrustStoreUsed.SuppliedAnchors
                    is TrustedRoots.SystemAnd -> TrustStoreUsed.SystemAndSupplied
                    TrustedRoots.System -> TrustStoreUsed.NotReported
                }
            } else {
                TrustStoreUsed.NotReported
            }

    /** [options] for the handshake over [transport]. */
    fun dial(
        options: Options,
        transport: Socket,
    ): NodeTlsDial {
        val dial = js("Object.assign({}, options)")
        dial.socket = transport
        // Node takes an Error it is given as the end of the connection.
        dial.checkServerIdentity = { _: String, certificate: dynamic ->
            try {
                requireName(certificate)
                undefined
            } catch (e: TransportException) {
                e
            }
        }
        return dial.unsafeCast<NodeTlsDial>()
    }

    private fun requireName(certificate: dynamic) {
        if (check is CertificateCheck.Required && check.hostname == HostnameCheck.Required) {
            requireCertificateNames(namesOf(certificate), host.certificateHost)
        }
    }

    /** Node's text of the names; a certificate without them, or none at all, has no such text. */
    private fun namesOf(certificate: dynamic): String {
        val text = certificate?.subjectaltname
        return if (jsTypeOf(text) == "string") text.unsafeCast<String>() else ""
    }

    /** Judges the server behind [secure], whose handshake is done just now. A chain that was asked for has passed Node, and so has its name. */
    fun judge(secure: Socket): NodeVerdict {
        if (secure.asDynamic().isSessionReused() == true) {
            sessions.resumed()
            return NodeVerdict.Accepted
        }
        val verdict =
            try {
                judged(secure)
            } catch (e: Throwable) {
                // Thrown out of an event of Node's it would end the process; and a server that could not be judged did not pass.
                NodeVerdict.Refused(TlsFault.Platform(PlatformDetail.Text("the server's certificate could not be judged: $e")))
            }
        if (verdict == NodeVerdict.Accepted) sessions.passed(standsUntil)
        return verdict
    }

    private var standsUntil: Instant = Instant.DISTANT_FUTURE

    @OptIn(InsecureTlsApi::class)
    private fun judged(secure: Socket): NodeVerdict {
        if (check == CertificateCheck.Skipped) return NodeVerdict.Accepted
        val sent = secure.sentCertificates()
        if (sent.isEmpty()) return refused(PeerCertificateRejection.NoPeerCertificate)
        val soFar =
            when (check) {
                is CertificateCheck.Required -> byItsPath(check, sent)
                is CertificateCheck.PinnedKey -> oneOf(check.pins, listOf(sent.first().keyPin()))
                is CertificateCheck.ShortLivedCertificate -> byItsHash(check, sent.first())
                is CertificateCheck.VerifiersOnly, CertificateCheck.Skipped -> NodeVerdict.Accepted
            }
        val verifiers = check.verifiersToAsk()
        if (soFar is NodeVerdict.Refused || verifiers.isEmpty()) return soFar
        return NodeVerdict.UpToTheApp(verifiers, PeerCertificateChain(host.certificateHost, sent.map { it.der() }, calendar.now()))
    }

    private fun byItsPath(
        check: CertificateCheck.Required,
        sent: List<NodeCertificate>,
    ): NodeVerdict.Last {
        val pins = check.pins
        val path =
            when (given) {
                // With a pin the path is always walked ([requiresAWalk]); were it not, the pin would be on none.
                RootsGiven.None, is RootsGiven.ToNode -> if (pins == KeyPins.None) return NodeVerdict.Accepted else CheckedPath.None
                is RootsGiven.Walked -> CheckedPath.of(sent, given.roots, calendar.now(), CertificateUse.Server)
            }
        return when (path) {
            is CheckedPath.Found ->
                when (pins) {
                    KeyPins.None -> NodeVerdict.Accepted
                    is KeyPins.AnyOf -> oneOf(pins, path.certificates.map { it.keyPin() })
                }
            CheckedPath.None ->
                refused(
                    PeerCertificateRejection.ChainNotVerified(
                        serverName = host.certificateHost,
                        verdict = ChainVerdict(ChainFault.UntrustedIssuer, nodeVerifyError(NO_ISSUER, NO_PATH)),
                        trustStore = trustStore,
                        chain = PresentedChain.NotReported,
                    ),
                )
        }
    }

    private fun oneOf(
        pins: KeyPins.AnyOf,
        keys: List<KeyPin>,
    ): NodeVerdict.Last =
        if (keys.any { it in pins.pins }) {
            NodeVerdict.Accepted
        } else {
            NodeVerdict.Refused(TransportFailure.Tls.KeyNotPinned(keys, pins.pins))
        }

    private fun byItsHash(
        check: CertificateCheck.ShortLivedCertificate,
        own: NodeCertificate,
    ): NodeVerdict.Last {
        val hash = own.sha256()
        if (check.hashes.none { it.value.contentEquals(hash) }) {
            return refusedByHash(CertificateHashPinningFailure.HashMismatch(check.hashes.size, "sha-256:" + hash.toHexString()))
        }
        val fields =
            parsePinnedLeafFieldsDer(own.der())
                ?: return refusedByHash(CertificateHashPinningFailure.CertificateParseFailed("its fields could not be read"))
        checkServerCertificatePinConstraints(fields, calendar.now())?.let { return refusedByHash(it) }
        standsUntil = fields.notAfter
        return NodeVerdict.Accepted
    }

    private fun refusedByHash(why: CertificateHashPinningFailure) = NodeVerdict.Refused(TransportFailure.Tls.CertificateHashPinning(why))

    private fun refused(why: PeerCertificateRejection) = NodeVerdict.Refused(TransportFailure.Tls.ServerCertificateRejected(why))

    private companion object {
        const val NO_ISSUER = "UNABLE_TO_GET_ISSUER_CERT_LOCALLY"
        const val NO_PATH = "no path of signatures leads from the server's certificate to a root of this check"
    }
}

/**
 * Whether [check] needs the path itself: for its pins, or because Node would trust more than it is given. It takes the authorities in a client's
 * PKCS#12 store for roots.
 */
internal fun requiresAWalk(
    check: CertificateCheck.Required,
    identity: ClientIdentityUse,
): Boolean = check.pins != KeyPins.None || (identity is ClientIdentityUse.Presents && identity.identity is TlsIdentity.Pkcs12)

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
