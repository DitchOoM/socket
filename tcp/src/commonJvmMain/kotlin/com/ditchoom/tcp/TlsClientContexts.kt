package com.ditchoom.tcp

import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.transport.tls.TrustedRoots
import java.security.KeyStore
import java.security.NoSuchAlgorithmException
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import kotlin.time.Clock

/**
 * The [SSLContext]s client connections share. A client's TLS sessions live in its context, kept by host and port, so a
 * reconnect resumes only through the context the earlier connection used.
 *
 * Resuming skips the server's certificate, so a context is shared only by connections whose whole check is equal, over the system's trust as it
 * stands now; one that asks a verifier has a context of its own. The [MOST] used last are kept. Lock-free.
 */
internal class TlsClientContexts(
    /** What tells the date a server's certificate is held to, where we do it and not the platform. */
    val calendar: Clock,
    /** Seam for tests: an uninitialised context. */
    private val newContext: () -> SSLContext = ::platformContext,
) {
    /** The one used last is first. */
    private val shared = AtomicReference<List<Shared>>(emptyList())

    private class Shared(
        val trust: TlsTrust,
        val context: SSLContext,
    )

    /** The context for a connection with [config]. Blocks (the trust store, the entropy source): not for the caller's thread. */
    fun of(config: TlsConfig): SSLContext {
        val trust = TlsTrust.of(config)
        // A context holds its key managers, so one that presents an identity is this connection's alone: parsed from the
        // caller's buffers each connect, and with no session cache shared with other connections.
        val presented = config.clientIdentity
        return when {
            presented is ClientIdentityUse.Presents -> initialised(trust, TlsIdentityKeys.keyManagers(presented.identity))
            trust.shared -> sharedFor(trust)
            else -> initialised(trust)
        }
    }

    private fun sharedFor(trust: TlsTrust): SSLContext {
        while (true) {
            val now = shared.get()
            val found = now.firstOrNull { it.trust == trust }
            if (found != null && found === now.first()) return found.context
            val used = found ?: Shared(trust, initialised(trust))
            // System trust that changed replaces what it was, sessions and all; and an app with a new check for every connect fills no memory.
            val others = now.filterNot { it.trust.check == trust.check }.take(MOST - 1)
            if (shared.compareAndSet(now, listOf(used) + others)) return used.context
        }
    }

    private fun initialised(
        trust: TlsTrust,
        keys: Array<KeyManager>? = null,
    ): SSLContext = newContext().apply { init(keys, trust.managers(calendar), seededRandom()) }

    companion object {
        /** How many checks have a context, and so sessions to resume, at a time. */
        const val MOST = 16

        /** This process's. */
        val Process = TlsClientContexts(TransportConfig.Default.clocks.wall)

        private fun platformContext(): SSLContext =
            try {
                SSLContext.getInstance("TLSv1.3")
            } catch (e: NoSuchAlgorithmException) {
                SSLContext.getInstance("TLSv1.2")
            }
    }
}

/** What a client connection accepts as its server's certificate; equal only when a session made under one may be resumed under the other. */
private class TlsTrust(
    val check: CertificateCheck,
    private val system: SystemTrust,
) {
    /** What to initialise a context with; null is the provider's own choice. */
    fun managers(calendar: Clock): Array<TrustManager>? =
        when {
            !checksTheChain(check) -> arrayOf(InsecureTrustManager())
            system === SystemTrust.Unknown -> if (check == systemChainAlone(check)) null else throw CertificateException(NO_MANAGER)
            else -> arrayOf(ServerCheckManager(check, chains(), calendar))
        }

    /** Who judges the chain: the system first, as a chain that leads to a public root is then judged with all the platform knows. */
    private fun chains(): List<X509ExtendedTrustManager> =
        when (check) {
            is CertificateCheck.Required ->
                when (val roots = check.roots) {
                    TrustedRoots.System -> system.managers()
                    is TrustedRoots.Only -> listOf(managerOver(roots.certificates))
                    is TrustedRoots.SystemAnd -> system.managers() + managerOver(roots.certificates)
                }
            else -> emptyList()
        }

    /** Whether connections share a context, and so its sessions. */
    val shared: Boolean get() = system !== SystemTrust.Unknown && !asksVerifiers(check)

    override fun equals(other: Any?): Boolean = other is TlsTrust && check == other.check && system == other.system

    override fun hashCode(): Int = check.hashCode()

    companion object {
        private const val NO_MANAGER = "the system's trust has no manager that can be asked for a path or beside other roots"

        fun of(config: TlsConfig): TlsTrust {
            val check = config.certificateCheck
            return TlsTrust(check, if (asksTheSystem(check)) SystemTrust.now() else SystemTrust.NotAsked)
        }

        private fun asksTheSystem(check: CertificateCheck): Boolean =
            check is CertificateCheck.Required && check.roots !is TrustedRoots.Only

        private fun systemChainAlone(check: CertificateCheck): CertificateCheck =
            if (check is CertificateCheck.Required) {
                CertificateCheck.Required.Default.withHostnameCheck(
                    check.hostname,
                )
            } else {
                CertificateCheck.Required.Default
            }

        /** A session shows a verifier no certificate, so what a verifier is asked about is never resumed. */
        @OptIn(InsecureTlsApi::class)
        private fun asksVerifiers(check: CertificateCheck): Boolean =
            when (check) {
                is CertificateCheck.Required -> check.verifiers.isNotEmpty()
                is CertificateCheck.PinnedKey -> check.verifiers.isNotEmpty()
                is CertificateCheck.ShortLivedCertificate -> check.verifiers.isNotEmpty()
                is CertificateCheck.VerifiersOnly -> true
                CertificateCheck.Skipped -> false
            }

        /** The provider's manager over the authorities in [pems] alone; on Android the app's network security configuration has no part in it. */
        private fun managerOver(pems: List<String>): X509ExtendedTrustManager {
            val certificates = CertificateFactory.getInstance("X.509")
            val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
            pems.forEachIndexed { i, pem ->
                store.setCertificateEntry("root$i", certificates.generateCertificate(pem.byteInputStream(Charsets.US_ASCII)))
            }
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
            return factory.trustManagers.firstNotNullOfOrNull { it as? X509ExtendedTrustManager }
                ?: throw CertificateException("the platform has no trust manager for roots of the app's own")
        }
    }
}

/** The system's part in a [TlsTrust]. */
private sealed interface SystemTrust {
    fun managers(): List<X509ExtendedTrustManager>

    /** The check looks at no root of the system's. */
    data object NotAsked : SystemTrust {
        override fun managers(): List<X509ExtendedTrustManager> = emptyList()
    }

    /**
     * The system's trust as it stands now. The same when it is the same manager (Android's is one per app), or the JDK's own over the same anchors
     * (it is made anew each time). Equal anchors say nothing about another provider's manager.
     */
    class Is(
        private val manager: X509ExtendedTrustManager,
        private val provider: String,
    ) : SystemTrust {
        private val anchors: Array<X509Certificate> by lazy(LazyThreadSafetyMode.PUBLICATION) { manager.acceptedIssuers }

        override fun managers(): List<X509ExtendedTrustManager> = listOf(manager)

        override fun equals(other: Any?): Boolean =
            other is Is &&
                (manager === other.manager || (provider == JDK && other.provider == JDK && anchors.contentEquals(other.anchors)))

        override fun hashCode(): Int = provider.hashCode()
    }

    /** The provider's own, which cannot be compared or asked: its context is not shared. */
    data object Unknown : SystemTrust {
        override fun managers(): List<X509ExtendedTrustManager> = emptyList()
    }

    companion object {
        private const val JDK = "SunJSSE"

        fun now(): SystemTrust {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            val extended = factory.trustManagers.firstNotNullOfOrNull { it as? X509ExtendedTrustManager }
            return extended?.let { Is(it, factory.provider.name) } ?: Unknown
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
