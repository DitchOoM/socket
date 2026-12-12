package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.transport.ClientAuth
import com.ditchoom.transport.ClientTrust
import com.ditchoom.transport.MinimumTlsVersion
import com.ditchoom.transport.ServerIdentity
import com.ditchoom.transport.ServerIdentityException
import com.ditchoom.transport.ServerIdentityFault
import com.ditchoom.transport.TlsServerConfig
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
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager

/** What a bound TLS server shares between its connections: its [SSLContext] (and so its session cache) and the protocols it enables. */
internal class JvmServerTls(
    val config: TlsServerConfig,
    val context: SSLContext,
    val protocols: Array<String>,
)

/** Builds a [JvmServerTls] from a [TlsServerConfig]. Blocks (key parsing, the trust store, entropy): not for the caller's thread. */
internal object TlsServerContexts {
    private const val ALIAS = "server"
    private const val PEM_BEGIN = "-----BEGIN PRIVATE KEY-----"
    private const val PEM_END = "-----END PRIVATE KEY-----"
    private const val PROBE_BYTES = 16
    private val KEY_ALGORITHMS = listOf("EC", "RSA", "Ed25519", "RSASSA-PSS")
    private val NO_PASSWORD = CharArray(0)

    fun of(config: TlsServerConfig): JvmServerTls {
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(identityStore(config.identity), NO_PASSWORD)
        val context =
            try {
                SSLContext.getInstance("TLSv1.3")
            } catch (e: GeneralSecurityException) {
                SSLContext.getInstance("TLSv1.2")
            }
        context.init(keys.keyManagers, trustManagers(config.clientAuth), seededRandom())
        val wanted =
            when (config.minimumVersion) {
                MinimumTlsVersion.Tls12 -> listOf("TLSv1.3", "TLSv1.2")
                MinimumTlsVersion.Tls13 -> listOf("TLSv1.3")
            }
        val supported = context.supportedSSLParameters.protocols.toSet()
        val protocols = wanted.filter { it in supported }.toTypedArray()
        if (protocols.isEmpty()) throw ServerIdentityException(ServerIdentityFault.ServerTlsUnsupported)
        return JvmServerTls(config, context, protocols)
    }

    private fun identityStore(identity: ServerIdentity): KeyStore =
        when (identity) {
            is ServerIdentity.Pem -> pemStore(identity)
            is ServerIdentity.Pkcs12 -> pkcs12Store(identity)
        }

    private fun pemStore(identity: ServerIdentity.Pem): KeyStore {
        val chain = certificates(identity.chain)
        if (chain.isEmpty()) throw ServerIdentityException(ServerIdentityFault.Incomplete)
        val key = privateKey(identity.privateKey)
        checkMatches(key, chain.first())
        return KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry(ALIAS, key, NO_PASSWORD, chain.toTypedArray())
        }
    }

    private fun pkcs12Store(identity: ServerIdentity.Pkcs12): KeyStore {
        val store = KeyStore.getInstance("PKCS12")
        try {
            store.load(ByteArrayInputStream(bytesOf(identity.store)), identity.password)
        } catch (e: IOException) {
            // JSSE reports a wrong password as an IOException caused by an UnrecoverableKeyException.
            val wrong = generateSequence<Throwable>(e) { it.cause }.any { it is UnrecoverableKeyException }
            throw ServerIdentityException(if (wrong) ServerIdentityFault.WrongPassword else ServerIdentityFault.Unreadable, e)
        } catch (e: GeneralSecurityException) {
            throw ServerIdentityException(ServerIdentityFault.Unreadable, e)
        }
        val alias =
            store.aliases().toList().firstOrNull { store.isKeyEntry(it) } ?: throw ServerIdentityException(ServerIdentityFault.Incomplete)
        val key = store.getKey(alias, identity.password) ?: throw ServerIdentityException(ServerIdentityFault.Incomplete)
        val chain = store.getCertificateChain(alias) ?: throw ServerIdentityException(ServerIdentityFault.Incomplete)
        // Re-keyed under the empty password every key manager here is initialised with.
        return KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry(ALIAS, key, NO_PASSWORD, chain)
        }
    }

    private fun certificates(pem: ReadBuffer): List<Certificate> =
        try {
            CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(bytesOf(pem))).toList()
        } catch (e: GeneralSecurityException) {
            throw ServerIdentityException(ServerIdentityFault.Unreadable, e)
        }

    private fun privateKey(pem: ReadBuffer): PrivateKey {
        val text = String(bytesOf(pem), Charsets.US_ASCII)
        val begin = text.indexOf(PEM_BEGIN)
        val end = text.indexOf(PEM_END)
        if (begin < 0 || end < begin) throw ServerIdentityException(ServerIdentityFault.Incomplete)
        val der =
            try {
                Base64.getMimeDecoder().decode(text.substring(begin + PEM_BEGIN.length, end))
            } catch (e: IllegalArgumentException) {
                throw ServerIdentityException(ServerIdentityFault.Unreadable, e)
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
        throw ServerIdentityException(ServerIdentityFault.UnsupportedKeyAlgorithm, failure)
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
        if (!matches) throw ServerIdentityException(ServerIdentityFault.KeyDoesNotMatch)
    }

    private fun trustManagers(auth: ClientAuth): Array<TrustManager>? =
        when (auth) {
            ClientAuth.None -> null
            is ClientAuth.Optional -> trust(auth.trust)
            is ClientAuth.Required -> trust(auth.trust)
        }

    private fun trust(trust: ClientTrust): Array<TrustManager> {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        when (trust) {
            ClientTrust.System -> factory.init(null as KeyStore?)
            is ClientTrust.Anchors ->
                factory.init(
                    KeyStore.getInstance("PKCS12").apply {
                        load(null, null)
                        certificates(trust.pem).forEachIndexed { i, cert -> setCertificateEntry("anchor$i", cert) }
                    },
                )
        }
        val extended = factory.trustManagers.firstOrNull { it is X509ExtendedTrustManager } as X509ExtendedTrustManager?
        // The reporting wrapper carries the refused chain for the typed rejection; any other manager is used as it is.
        return arrayOf(extended?.let { ChainReportingTrustManager(it) } ?: factory.trustManagers.first())
    }

    /** [buffer]'s bytes from its position to its limit; its position does not move. The one copy a platform key API needs, made once at bind. */
    @Suppress("NoByteArrayInProd") // JCA's CertificateFactory / KeyFactory / KeyStore take bytes
    private fun bytesOf(buffer: ReadBuffer): ByteArray {
        val from = buffer.position()
        return ByteArray(buffer.remaining()) { buffer[from + it] }
    }
}
