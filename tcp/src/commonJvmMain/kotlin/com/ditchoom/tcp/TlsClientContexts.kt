package com.ditchoom.tcp

import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import java.security.KeyStore
import java.security.NoSuchAlgorithmException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/**
 * The [SSLContext]s client connections share. A client's TLS sessions live in its context, kept by host and port, so a
 * reconnect resumes only through the context the earlier connection used.
 *
 * Resuming skips the server's certificate, so a context is shared only by connections that check the same: one for the
 * system's trust as it stands now with the name checked, one with it not, and one for no check at all. Lock-free.
 */
internal class TlsClientContexts(
    /** Seam for tests: an uninitialised context. */
    private val newContext: () -> SSLContext = ::platformContext,
) {
    private val shared = AtomicReference<Map<TlsTrust, SSLContext>>(emptyMap())

    /** The context for a connection with [config]. Blocks (the trust store, the entropy source): not for the caller's thread. */
    fun of(config: TlsConfig): SSLContext {
        val trust = TlsTrust.of(config)
        // A context holds its key managers, so one that presents an identity is this connection's alone: parsed from the
        // caller's buffers each connect, and with no session cache shared with other connections.
        val presented = config.clientIdentity
        if (presented is ClientIdentityUse.Presents) return initialised(trust, TlsIdentityKeys.keyManagers(presented.identity))
        return when (trust) {
            is TlsTrust.Unknown -> initialised(trust)
            is TlsTrust.Unchecked, is TlsTrust.System -> sharedFor(trust)
        }
    }

    private fun sharedFor(trust: TlsTrust): SSLContext {
        while (true) {
            val now = shared.get()
            now[trust]?.let { return it }
            val made = initialised(trust)
            // System trust that changed replaces what it was, sessions and all.
            val kept = if (trust is TlsTrust.System) now.filterKeys { !(it is TlsTrust.System && it.hostname == trust.hostname) } else now
            if (shared.compareAndSet(now, kept + (trust to made))) return made
        }
    }

    private fun initialised(
        trust: TlsTrust,
        keys: Array<KeyManager>? = null,
    ): SSLContext = newContext().apply { init(keys, trust.managers(), seededRandom()) }

    companion object {
        /** This process's. */
        val Process = TlsClientContexts()

        private fun platformContext(): SSLContext =
            try {
                SSLContext.getInstance("TLSv1.3")
            } catch (e: NoSuchAlgorithmException) {
                SSLContext.getInstance("TLSv1.2")
            }
    }
}

/** What a client connection accepts as its server's certificate; equal only when a session made under one may be resumed under the other. */
private sealed interface TlsTrust {
    /** What to initialise a context with; null is the provider's own choice. */
    fun managers(): Array<TrustManager>?

    /** Every chain. */
    data object Unchecked : TlsTrust {
        override fun managers(): Array<TrustManager> = arrayOf(InsecureTrustManager())
    }

    /**
     * The system's trust, the name checked as [hostname] says. The same when it is the same manager (Android's is one per
     * app), or the JDK's own over the same anchors (it is made anew each time), and the same name check: Conscrypt resumes
     * a session whatever check made it. Equal anchors say nothing about another provider's manager.
     */
    class System(
        private val manager: X509ExtendedTrustManager,
        private val provider: String,
        val hostname: HostnameCheck,
    ) : TlsTrust {
        private val anchors: Array<X509Certificate> by lazy(LazyThreadSafetyMode.PUBLICATION) { manager.acceptedIssuers }

        override fun managers(): Array<TrustManager> = arrayOf(ChainReportingTrustManager(manager, hostname))

        override fun equals(other: Any?): Boolean =
            other is System &&
                hostname == other.hostname &&
                (manager === other.manager || (provider == JDK && other.provider == JDK && anchors.contentEquals(other.anchors)))

        override fun hashCode(): Int = hostname.hashCode()
    }

    /** The provider's own, which cannot be compared: its context is not shared. */
    data object Unknown : TlsTrust {
        override fun managers(): Array<TrustManager>? = null
    }

    companion object {
        private const val JDK = "SunJSSE"

        fun of(config: TlsConfig): TlsTrust {
            val check = config.certificateCheck as? CertificateCheck.Required ?: return Unchecked
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            val extended = factory.trustManagers.firstOrNull { it is X509ExtendedTrustManager } as X509ExtendedTrustManager?
            return extended?.let { System(it, factory.provider.name, check.hostname) } ?: Unknown
        }
    }
}

/**
 * The engines' randomness, seeded here (on Dispatchers.IO) so that no engine reads the entropy source
 * on its caller's thread: a TLS 1.3 NewSessionTicket the
 * server sends after the handshake is consumed in [JvmTlsHandler.unwrap] and draws a session id, and a TLS 1.2
 * CBC record sealed in [JvmTlsHandler.wrap] draws its IV. With `context.init(…, null)` the engine would use the
 * platform default, which on Linux and macOS is NativePRNG: it re-reads /dev/urandom whenever its
 * small buffer is spent or more than 100 ms old, so those draws were file reads on the caller's
 * thread. The JDK's DRBG (NIST SP 800-90A Hash_DRBG) reads its seed when it is first used, again after
 * 100,000 draws, and is otherwise pure computation. Android has no "DRBG"; its default (Conscrypt, BoringSSL's
 * RAND_bytes) does no file I/O, so it is used there as is.
 */
internal fun seededRandom(): SecureRandom {
    val random =
        try {
            SecureRandom.getInstance("DRBG")
        } catch (e: NoSuchAlgorithmException) {
            SecureRandom()
        }
    // The first draw instantiates (seeds) a DRBG; make it here, on Dispatchers.IO.
    random.nextLong()
    return random
}

/**
 * Trust manager that accepts all certificates.
 * WARNING: Only use for development and testing.
 */
private class InsecureTrustManager : X509TrustManager {
    override fun checkClientTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
    ) {}

    override fun checkServerTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
    ) {}

    override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
}
