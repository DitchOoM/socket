@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.wrapNodeBuffer
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.nodeModule
import com.ditchoom.transport.tls.KeyPin
import org.khronos.webgl.Uint8Array
import kotlin.js.Date
import kotlin.time.Instant

/** Node's `crypto.X509Certificate`, as far as a peer is judged by it. */
internal external interface NodeCertificate {
    val subject: String
    val issuer: String

    /** Whether its `basicConstraints` say that it may issue others. */
    val ca: Boolean

    /** The object ids of its `extendedKeyUsage`, an array of texts; undefined without one. */
    val keyUsage: dynamic
    val validFrom: String
    val validTo: String
    val fingerprint256: String
    val raw: Uint8Array

    /** A `KeyObject`; it throws for a key that OpenSSL does not know. */
    val publicKey: dynamic

    /** Whether [other]'s name, key id and key usage fit an issuer of this one. No signature is looked at. */
    fun checkIssued(other: NodeCertificate): Boolean

    /** Whether the holder of [publicKey] signed this one. Nothing else is looked at. */
    fun verify(publicKey: dynamic): Boolean
}

/** The certificate in one PEM block. */
@Suppress("UNUSED_VARIABLE") // read by the js() below
internal fun nodeCertificateOf(pem: String): NodeCertificate {
    val x509 = nodeModule("crypto").X509Certificate
    return js("new x509(pem)").unsafeCast<NodeCertificate>()
}

/**
 * What the peer sent, its own certificate first, in the order it sent them; empty when it sent none, and only its own on a resumed session. To be asked once in a connection's life:
 * up to Node 26.2 at least, reading the list takes it away from Node. `getPeerCertificate(true)` is another list, put together by names, with
 * roots of this side in it and without what fits no name.
 */
internal fun Socket.sentCertificates(): List<NodeCertificate> {
    val sent = ArrayList<NodeCertificate>()
    var next = asDynamic().getPeerX509Certificate()
    while (next != undefined) {
        sent.add(next.unsafeCast<NodeCertificate>())
        next = next.issuerCertificate
    }
    return sent
}

internal fun NodeCertificate.der(): ReadBuffer = PlatformBuffer.wrapNodeBuffer(raw)

internal fun NodeCertificate.sha256(): ReadBuffer = sha256Of(raw)

internal fun NodeCertificate.keyPin(): KeyPin =
    KeyPin.ofDigest(sha256Of(publicKey.export(js("({ type: 'spki', format: 'der' })")).unsafeCast<Uint8Array>()))

private fun sha256Of(bytes: Uint8Array): ReadBuffer =
    PlatformBuffer.wrapNodeBuffer(
        nodeModule("crypto")
            .createHash("sha256")
            .update(bytes)
            .digest()
            .unsafeCast<Uint8Array>(),
    )

/** What a peer shows its certificate for, by the names that an `extendedKeyUsage` has for it: an authority with one issues for no other use. */
internal enum class CertificateUse(
    private vararg val names: String,
) {
    /** The second and third are older names, of Microsoft and Netscape, that OpenSSL still takes. */
    Server("1.3.6.1.5.5.7.3.1", "1.3.6.1.4.1.311.10.3.3", "2.16.840.1.113730.4.1"),
    Client("1.3.6.1.5.5.7.3.2"),
    ;

    fun allowedBy(authority: NodeCertificate): Boolean {
        val uses = authority.keyUsage
        return uses == undefined || uses.unsafeCast<Array<String>>().any { it in names }
    }
}

/**
 * The path by which a peer's own certificate leads to a trusted root, walked here because Node keeps it to itself. A step is taken only to a
 * certificate that is an authority for this use, valid now, fits by name and signed the one before it.
 */
internal sealed interface CheckedPath {
    /** From the peer's own certificate to the root. */
    class Found(
        val certificates: List<NodeCertificate>,
    ) : CheckedPath

    data object None : CheckedPath

    companion object {
        /** The path of the first of [sent] to one of [roots]; the rest of [sent] may be on it. Roots are looked at first, as OpenSSL does. */
        fun of(
            sent: List<NodeCertificate>,
            roots: NodeRoots,
            now: Instant,
            use: CertificateUse,
        ): CheckedPath = PathWalk(sent, roots, now, use).from(listOf(sent.first()))

        /** The most issuers above a peer's own certificate, and the most signatures looked at: what a peer sends must not keep this side busy. */
        const val MOST_ISSUERS = 9
        const val MOST_SIGNATURES = 64
    }
}

private class PathWalk(
    sent: List<NodeCertificate>,
    private val roots: NodeRoots,
    private val now: Instant,
    private val use: CertificateUse,
) {
    private val issuers = roots.certificates + sent.drop(1)
    private var signatures = 0

    fun from(path: List<NodeCertificate>): CheckedPath {
        val last = path.last()
        if (roots.endWith(last)) return CheckedPath.Found(path)
        if (path.size > CheckedPath.MOST_ISSUERS) return CheckedPath.None
        for (issuer in issuers) {
            if (path.any { it.fingerprint256 == issuer.fingerprint256 } || !issued(last, issuer)) continue
            val found = from(path + issuer)
            if (found is CheckedPath.Found) return found
        }
        return CheckedPath.None
    }

    private fun issued(
        certificate: NodeCertificate,
        by: NodeCertificate,
    ): Boolean {
        if (!by.ca || !use.allowedBy(by) || !by.isValidAt(now) || !certificate.checkIssued(by)) return false
        return signatures++ < CheckedPath.MOST_SIGNATURES && certificate.isSignedBy(by)
    }
}

/** A date Node writes in a way that cannot be read is no date the certificate is valid at. */
private fun NodeCertificate.isValidAt(now: Instant): Boolean {
    val at = now.toEpochMilliseconds().toDouble()
    return Date.parse(validFrom) <= at && at <= Date.parse(validTo)
}

/** A key that OpenSSL cannot use signed nothing. */
internal fun NodeCertificate.isSignedBy(issuer: NodeCertificate): Boolean =
    try {
        verify(issuer.publicKey)
    } catch (_: Throwable) {
        false
    }
