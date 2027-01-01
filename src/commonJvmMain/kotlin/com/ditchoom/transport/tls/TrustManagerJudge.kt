@file:OptIn(InternalSocketApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.transport.tls

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.toNativeData
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PresentedCertificate
import com.ditchoom.transport.PresentedChain
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.chainVerdictOf
import com.ditchoom.transport.requireCertificateNames
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/** The trust managers of the system's default trust. */
@InternalSocketApi
fun defaultTrustManagers(): Array<TrustManager> =
    TrustManagerFactory
        .getInstance(TrustManagerFactory.getDefaultAlgorithm())
        .apply { init(null as KeyStore?) }
        .trustManagers

/** The trust managers over the authorities in [pems] alone; on Android the app's network security configuration has no part in them. */
@InternalSocketApi
fun trustManagersOver(pems: List<String>): Array<TrustManager> {
    val certificates = CertificateFactory.getInstance("X.509")
    val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
    pems.forEachIndexed { i, pem ->
        store.setCertificateEntry("root$i", certificates.generateCertificate(pem.byteInputStream(Charsets.US_ASCII)))
    }
    return TrustManagerFactory
        .getInstance(TrustManagerFactory.getDefaultAlgorithm())
        .apply { init(store) }
        .trustManagers
}

/** How a platform's own TLS asks a trust manager that is no [X509ExtendedTrustManager]. It returns for a chain that is trusted and throws for any other. */
@InternalSocketApi
fun interface AskPlainManager {
    fun ask(
        manager: X509TrustManager,
        chain: Array<X509Certificate>,
        keyExchange: String,
        serverName: String,
    )
}

/**
 * The chain put to the trust manager among [managers], and the certificate then held to the server's name.
 *
 * An [X509ExtendedTrustManager] sees a handshake with that name ([ServerHandshake]), whose key exchange is [keyExchange], and applies what
 * is configured for the name. A provider that has only a plain [X509TrustManager] is asked as [askPlain] does. Then the certificate has to
 * name the server ([requireCertificateNames]), unless [hostname] says that its name does not count. Whatever keeps the check from an answer is a refusal: no manager, a certificate it cannot read, anything thrown.
 *
 * The manager blocks its thread, so it runs on one of [CHECK_THREADS] and the connect, which bounds it, only awaits it.
 */
@InternalSocketApi
fun trustManagerJudge(
    keyExchange: String,
    askPlain: AskPlainManager,
    hostname: HostnameCheck = HostnameCheck.Required,
    /** The roots that the managers have, for a refusal to name. */
    used: TrustStoreUsed = TrustStoreUsed.SystemAnchors,
    /** Whose chain it is asked about; a client's is put to the manager's client check, which holds it to the use a client's certificate is for. */
    role: ChainRole = ChainRole.Server,
    managers: () -> Array<TrustManager>,
): ChainJudge {
    val threads = Dispatchers.IO.limitedParallelism(CHECK_THREADS)
    return ChainJudge { serverName, chain ->
        val running = CoroutineScope(threads).async { verdictOf(managers, keyExchange, askPlain, hostname, used, role, serverName, chain) }
        try {
            running.await()
        } catch (e: CancellationException) {
            running.cancel()
            throw e
        }
    }
}

private fun verdictOf(
    managers: () -> Array<TrustManager>,
    keyExchange: String,
    askPlain: AskPlainManager,
    hostname: HostnameCheck,
    used: TrustStoreUsed,
    role: ChainRole,
    serverName: String,
    chain: List<ReadBuffer>,
): SystemTrustVerdict {
    var presented: PresentedChain = PresentedChain.NotReported
    return try {
        val certificates = certificatesOf(chain)
        presented =
            PresentedChain.Certificates(
                certificates.map { PresentedCertificate(it.subjectX500Principal.text(), it.issuerX500Principal.text()) },
            )
        val asked = checkChain(managers(), certificates, keyExchange, askPlain, hostname, role, serverName)
        if (hostname == HostnameCheck.Required) requireCertificateNames(certificates.first(), serverName)
        SystemTrustVerdict.Trusted {
            when (role) {
                ChainRole.Server -> checkedPath(asked, certificates, keyExchange, serverName)
                ChainRole.Client -> builtPath(asked, certificates)
            }.map { it.der() }
        }
    } catch (e: Throwable) {
        // An Error too (a provider that does not link, say): the connect owes its caller a typed failure, and the check gave no answer.
        SystemTrustVerdict.Refused(
            PeerCertificateRejection.ChainNotVerified(serverName, chainVerdictOf(e), used, presented),
        )
    }
}

private fun checkChain(
    managers: Array<TrustManager>,
    certificates: Array<X509Certificate>,
    keyExchange: String,
    askPlain: AskPlainManager,
    hostname: HostnameCheck,
    role: ChainRole,
    serverName: String,
): X509TrustManager {
    val asked = managers.filterIsInstance<X509TrustManager>()
    val manager =
        asked.firstOrNull { it is X509ExtendedTrustManager } ?: asked.firstOrNull()
            ?: throw CertificateException("the default trust has no manager for X.509 certificates")
    when (role) {
        ChainRole.Server ->
            when (manager) {
                is X509ExtendedTrustManager ->
                    manager.checkServerTrusted(certificates, keyExchange, ServerHandshake(serverName, certificates, hostname, role))
                else -> askPlain.ask(manager, certificates, keyExchange, serverName)
            }
        ChainRole.Client ->
            when (manager) {
                is X509ExtendedTrustManager ->
                    manager.checkClientTrusted(certificates, keyExchange, ServerHandshake(serverName, certificates, hostname, role))
                else -> manager.checkClientTrusted(certificates, keyExchange)
            }
    }
    return manager
}

private fun X500Principal.text(): String = getName(X500Principal.RFC2253)

private fun certificatesOf(chain: List<ReadBuffer>): Array<X509Certificate> {
    val factory = CertificateFactory.getInstance("X.509")
    return Array(chain.size) { index ->
        val der = chain[index].toNativeData().byteBuffer
        val certificate = factory.generateCertificate(DerInput(der)) as X509Certificate
        if (der.hasRemaining()) throw CertificateException("certificate $index has bytes after its end")
        certificate
    }
}

/** [der] as the stream a [CertificateFactory] reads. */
private class DerInput(
    private val der: ByteBuffer,
) : InputStream() {
    override fun available(): Int = der.remaining()

    override fun read(): Int = if (der.hasRemaining()) der.get().toInt() and 0xFF else -1

    @Suppress("NoByteArrayInProd") // java.io.InputStream's bulk read, which CertificateFactory calls
    override fun read(
        into: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (length == 0) return 0
        if (!der.hasRemaining()) return -1
        val taken = minOf(length, der.remaining())
        der.get(into, offset, taken)
        return taken
    }
}

/** Threads a slow trust manager may hold; a check past them waits, and its connect's deadline ends it as not trusted. */
@InternalSocketApi
const val CHECK_THREADS = 4
