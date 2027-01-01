package com.ditchoom.transport.tls

import java.nio.ByteBuffer
import java.security.Principal
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSessionContext

/**
 * A client's handshake with [serverName], whose server presented [chain], as far as a trust manager looks at one: its session with
 * the peer's name and certificates, and parameters that ask for the name check of HTTPS. Another TLS library runs the handshake; this only
 * tells the manager of it.
 */
internal class ServerHandshake(
    private val serverName: String,
    private val chain: Array<X509Certificate>,
    private val hostname: HostnameCheck,
    private val role: ChainRole,
) : SSLEngine(serverName, NO_PORT) {
    private val session = PresentedSession(serverName, chain)

    override fun getHandshakeSession(): SSLSession = session

    override fun getSession(): SSLSession = session

    override fun getSSLParameters(): SSLParameters =
        SSLParameters(enabledCipherSuites, enabledProtocols).apply {
            // Without it a manager is told the name, which it may have rules for, and does not hold the certificate to it.
            if (hostname == HostnameCheck.Required) endpointIdentificationAlgorithm = "HTTPS"
        }

    override fun getSupportedCipherSuites(): Array<String> = arrayOf(TLS13_SUITE)

    override fun getEnabledCipherSuites(): Array<String> = arrayOf(TLS13_SUITE)

    override fun getSupportedProtocols(): Array<String> = arrayOf(TLS13)

    override fun getEnabledProtocols(): Array<String> = arrayOf(TLS13)

    override fun getUseClientMode(): Boolean = role == ChainRole.Server

    override fun getNeedClientAuth(): Boolean = false

    override fun getWantClientAuth(): Boolean = false

    override fun getEnableSessionCreation(): Boolean = false

    override fun isInboundDone(): Boolean = true

    override fun isOutboundDone(): Boolean = true

    override fun getHandshakeStatus(): SSLEngineResult.HandshakeStatus = SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING

    override fun getDelegatedTask(): Runnable? = null

    override fun wrap(
        sources: Array<out ByteBuffer>,
        offset: Int,
        length: Int,
        into: ByteBuffer,
    ): SSLEngineResult = throw NotACipher()

    override fun unwrap(
        source: ByteBuffer,
        into: Array<out ByteBuffer>,
        offset: Int,
        length: Int,
    ): SSLEngineResult = throw NotACipher()

    override fun beginHandshake() = throw NotACipher()

    override fun closeInbound() = Unit

    override fun closeOutbound() = Unit

    override fun setEnabledCipherSuites(suites: Array<out String>) = throw NotACipher()

    override fun setEnabledProtocols(protocols: Array<out String>) = throw NotACipher()

    override fun setUseClientMode(mode: Boolean) = throw NotACipher()

    override fun setNeedClientAuth(need: Boolean) = throw NotACipher()

    override fun setWantClientAuth(want: Boolean) = throw NotACipher()

    override fun setEnableSessionCreation(flag: Boolean) = throw NotACipher()
}

/** The session of [ServerHandshake]. It holds no secrets and is in no cache. */
private class PresentedSession(
    private val serverName: String,
    private val chain: Array<X509Certificate>,
) : SSLSession {
    override fun getPeerHost(): String = serverName

    override fun getPeerPort(): Int = NO_PORT

    override fun getPeerCertificates(): Array<Certificate> = Array(chain.size) { chain[it] }

    @Deprecated("The interface's own, for an old certificate type")
    @Suppress("DEPRECATION", "removal")
    override fun getPeerCertificateChain(): Array<javax.security.cert.X509Certificate> =
        throw SSLPeerUnverifiedException("use getPeerCertificates")

    override fun getPeerPrincipal(): Principal = chain.first().subjectX500Principal

    override fun getProtocol(): String = TLS13

    override fun getCipherSuite(): String = TLS13_SUITE

    @Suppress("NoByteArrayInProd") // javax.net.ssl.SSLSession.getId() returns a byte[]
    override fun getId(): ByteArray = ByteArray(0)

    override fun isValid(): Boolean = false

    override fun invalidate() = Unit

    override fun getSessionContext(): SSLSessionContext? = null

    override fun getCreationTime(): Long = 0

    override fun getLastAccessedTime(): Long = 0

    override fun getLocalCertificates(): Array<Certificate>? = null

    override fun getLocalPrincipal(): Principal? = null

    override fun getPacketBufferSize(): Int = 0

    override fun getApplicationBufferSize(): Int = 0

    override fun putValue(
        name: String,
        value: Any,
    ) = Unit

    override fun getValue(name: String): Any? = null

    override fun removeValue(name: String) = Unit

    override fun getValueNames(): Array<String> = emptyArray()
}

/** [ServerHandshake] was asked to encrypt, decrypt or be configured. */
internal class NotACipher : UnsupportedOperationException()

private const val NO_PORT = -1
private const val TLS13 = "TLSv1.3"
private const val TLS13_SUITE = "TLS_AES_128_GCM_SHA256"
