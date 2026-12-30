package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.TlsIdentity
import java.io.ByteArrayInputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.UnrecoverableKeyException
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory

/**
 * A [TlsIdentity] as JSSE key managers: what a TLS server presents to its clients and what a TLS client presents when a
 * server asks for a certificate (mutual TLS). Blocks (key parsing): not for the caller's thread. Throws
 * [TransportFailure.Tls.IdentityUnusable] for an identity that cannot be used.
 */
internal object TlsIdentityKeys {
    private const val ALIAS = "server"
    private const val PEM_BEGIN = "-----BEGIN PRIVATE KEY-----"
    private const val PEM_END = "-----END PRIVATE KEY-----"
    private const val PROBE_BYTES = 16
    private val KEY_ALGORITHMS = listOf("EC", "RSA", "Ed25519", "RSASSA-PSS")
    private val NO_PASSWORD = CharArray(0)

    fun keyManagers(identity: TlsIdentity): Array<KeyManager> {
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(identityStore(identity), NO_PASSWORD)
        return keys.keyManagers
    }

    private fun identityStore(identity: TlsIdentity): KeyStore =
        when (identity) {
            is TlsIdentity.Pem -> pemStore(identity)
            is TlsIdentity.Pkcs12 -> pkcs12Store(identity)
        }

    private fun pemStore(identity: TlsIdentity.Pem): KeyStore {
        val chain = certificates(identity.chain)
        if (chain.isEmpty()) throw TransportException(TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Incomplete))
        val key = privateKey(identity.privateKey)
        checkMatches(key, chain.first())
        return KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry(ALIAS, key, NO_PASSWORD, chain.toTypedArray())
        }
    }

    private fun pkcs12Store(identity: TlsIdentity.Pkcs12): KeyStore {
        val store = KeyStore.getInstance("PKCS12")
        try {
            store.load(ByteArrayInputStream(bytesOf(identity.store)), identity.password)
        } catch (e: IOException) {
            // JSSE reports a wrong password as an IOException caused by an UnrecoverableKeyException.
            val wrong = generateSequence<Throwable>(e) { it.cause }.any { it is UnrecoverableKeyException }
            throw TransportException(
                TransportFailure.Tls.IdentityUnusable(if (wrong) TlsIdentityFault.WrongPassword else TlsIdentityFault.Unreadable),
                e,
            )
        } catch (e: GeneralSecurityException) {
            throw TransportException(TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Unreadable), e)
        }
        val alias =
            store.aliases().toList().firstOrNull { store.isKeyEntry(it) }
                ?: throw TransportException(TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Incomplete))
        val key =
            store.getKey(alias, identity.password)
                ?: throw TransportException(TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Incomplete))
        val chain =
            store.getCertificateChain(alias) ?: throw TransportException(TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Incomplete))
        // Re-keyed under the empty password every key manager here is initialised with.
        return KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry(ALIAS, key, NO_PASSWORD, chain)
        }
    }

    fun certificates(pem: ReadBuffer): List<Certificate> =
        try {
            CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(bytesOf(pem))).toList()
        } catch (e: GeneralSecurityException) {
            throw TransportException(TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Unreadable), e)
        }

    private fun privateKey(pem: ReadBuffer): PrivateKey {
        val text = String(bytesOf(pem), Charsets.US_ASCII)
        val begin = text.indexOf(PEM_BEGIN)
        val end = text.indexOf(PEM_END)
        if (begin < 0 || end < begin) throw TransportException(TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Incomplete))
        val der =
            try {
                Base64.getMimeDecoder().decode(text.substring(begin + PEM_BEGIN.length, end))
            } catch (e: IllegalArgumentException) {
                throw TransportException(TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Unreadable), e)
            }
        val spec = PKCS8EncodedKeySpec(der)
        var failure: Exception? = null
        for (algorithm in KEY_ALGORITHMS) {
            try {
                return KeyFactory.getInstance(algorithm).generatePrivate(spec)
            } catch (e: GeneralSecurityException) {
                failure = e
            }
        }
        throw TransportException(
            TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.UnsupportedKeyAlgorithm),
            failure,
        )
    }

    /** Signs and verifies once: a key that is not the leaf's fails the bind, not every handshake. Keys with no plain signature are not checked. */
    private fun checkMatches(
        key: PrivateKey,
        leaf: Certificate,
    ) {
        val algorithm =
            when (key.algorithm) {
                "EC" -> "SHA256withECDSA"
                "RSA" -> "SHA256withRSA"
                else -> return
            }
        val matches =
            try {
                val probe = ByteArray(PROBE_BYTES)
                val signer = Signature.getInstance(algorithm)
                signer.initSign(key)
                signer.update(probe)
                val signature = signer.sign()
                val verifier = Signature.getInstance(algorithm)
                verifier.initVerify(leaf)
                verifier.update(probe)
                verifier.verify(signature)
            } catch (e: GeneralSecurityException) {
                false
            }
        if (!matches) throw TransportException(TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.KeyDoesNotMatch))
    }

    /** [buffer]'s bytes from its position to its limit; its position does not move. The one copy a platform key API needs, made once at bind. */
    @Suppress("NoByteArrayInProd") // JCA's CertificateFactory / KeyFactory / KeyStore take bytes
    fun bytesOf(buffer: ReadBuffer): ByteArray {
        val from = buffer.position()
        return ByteArray(buffer.remaining()) { buffer[from + it] }
    }
}
