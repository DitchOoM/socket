package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PresentedChain
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.tls.AskPlainManager
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.SystemTrustVerdict
import com.ditchoom.transport.tls.eitherTrusts
import com.ditchoom.transport.tls.publicKeysIn
import com.ditchoom.transport.tls.trustManagerJudge
import com.ditchoom.transport.tls.trustManagersOver
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

/** The chain check that asks a trust manager, with the JDK's own manager over one test root and with managers that misbehave. */
class TrustManagerChainTrustTests {
    private fun pem(name: String): String = checkNotNull(javaClass.classLoader.getResource("certs/trust/$name")) { name }.readText()

    private fun certificate(name: String): X509Certificate =
        checkNotNull(javaClass.classLoader.getResourceAsStream("certs/trust/$name")) { name }.use {
            CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
        }

    private fun der(bytes: ByteArray): ReadBuffer =
        BufferFactory.managed().allocate(bytes.size.bytes).apply {
            bytes.forEach { writeByte(it) }
            resetForRead()
        }

    private fun chain(vararg names: String): List<ReadBuffer> = names.map { der(certificate(it).encoded) }

    private fun managersOver(root: String): Array<TrustManager> {
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
        store.setCertificateEntry("root", certificate(root))
        return TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }.trustManagers
    }

    private fun verdict(
        serverName: String,
        chain: List<ReadBuffer>,
        managers: () -> Array<TrustManager>,
    ): SystemTrustVerdict = recordedBlocking { trustManagerJudge(KEY_EXCHANGE, chainAlone, managers = managers).judge(serverName, chain) }

    private fun fault(verdict: SystemTrustVerdict): ChainFault =
        assertIs<PeerCertificateRejection.ChainNotVerified>(assertIs<SystemTrustVerdict.Refused>(verdict).rejection).verdict.fault

    @Test
    fun aChainToATrustedRootForItsNameIsTrusted() {
        assertIs<SystemTrustVerdict.Trusted>(verdict("anchored.test", chain("app.crt")) { managersOver("app.ca.crt") })
    }

    @Test
    fun aNameTheCertificateDoesNotHaveIsRefused() =
        assertEquals(ChainFault.NameMismatch, fault(verdict("other.test", chain("app.crt")) { managersOver("app.ca.crt") }))

    @Test
    fun aChainToAnotherRootIsRefusedAndTold() {
        val refused = verdict("anchored.test", chain("app.crt", "app.ca.crt")) { managersOver("user.ca.crt") }
        assertEquals(ChainFault.UntrustedIssuer, fault(refused))
        val rejection = (refused as SystemTrustVerdict.Refused).rejection as PeerCertificateRejection.ChainNotVerified
        assertEquals(2, assertIs<PresentedChain.Certificates>(rejection.chain).certificates.size)
    }

    @Test
    fun aNameThatIsNotLookedAtLeavesTheChain() {
        val anyName = trustManagerJudge(KEY_EXCHANGE, chainAlone, HostnameCheck.Skipped) { managersOver("app.ca.crt") }
        recordedBlocking {
            assertIs<SystemTrustVerdict.Trusted>(anyName.judge("other.test", chain("app.crt")))
            assertEquals(ChainFault.UntrustedIssuer, fault(anyName.judge("other.test", chain("user.crt"))))
        }
    }

    /** Android asks its own trust and then the app's roots. The path is of the one that trusted, and of two refusals the one that knew the root is told. */
    @Test
    fun rootsOfTheAppsOwnStandBesideTheSystems() {
        fun over(root: String) =
            trustManagerJudge(KEY_EXCHANGE, chainAlone, used = TrustStoreUsed.SystemAndSupplied) {
                trustManagersOver(listOf(pem(root)))
            }
        recordedBlocking {
            for (both in listOf(
                eitherTrusts(over("app.ca.crt"), over("user.ca.crt")),
                eitherTrusts(over("user.ca.crt"), over("app.ca.crt")),
            )) {
                val trusted = assertIs<SystemTrustVerdict.Trusted>(both.judge("anchored.test", chain("app.crt", "user.ca.crt")))
                assertEquals(listOf("app.crt", "app.ca.crt").map { der(certificate(it).encoded) }, trusted.path())
                assertEquals(ChainFault.NameMismatch, fault(both.judge("other.test", chain("app.crt"))))
                assertEquals(
                    ChainFault.UntrustedIssuer,
                    fault(eitherTrusts(over("user.ca.crt"), over("user.ca.crt")).judge("anchored.test", chain("app.crt"))),
                )
            }
        }
    }

    /** The key a pin is made of, walked out of the certificate, is Java's reading of it. */
    @Test
    fun theKeyInACertificateIsTheOneJavaReads() {
        for (name in listOf("app.crt", "app.ca.crt", "user.crt", "user.ca.crt")) {
            val certificate = certificate(name)
            assertEquals(listOf(der(certificate.publicKey.encoded)), publicKeysIn(listOf(der(certificate.encoded))), name)
        }
    }

    @Test
    fun aCheckThatCannotRunRefuses() {
        fault(verdict("anchored.test", chain("app.crt")) { emptyArray() })
        fault(verdict("anchored.test", chain("app.crt")) { throw IllegalStateException("no trust store") })
        fault(verdict("anchored.test", chain("app.crt")) { arrayOf(Manager { _, _ -> throw NullPointerException() }) })
        fault(verdict("anchored.test", chain("app.crt")) { arrayOf(Manager { _, _ -> throw NoSuchMethodError() }) })
        fault(verdict("anchored.test", chain("app.crt")) { throw NoClassDefFoundError() })
        fault(verdict("anchored.test", listOf(der(ByteArray(40)))) { managersOver("app.ca.crt") })
        fault(verdict("anchored.test", listOf(der(certificate("app.crt").encoded + 0))) { managersOver("app.ca.crt") })
    }

    /** What a manager reads a name and a wish for the name check from. */
    @Test
    fun theManagerIsAskedWithTheNameAndForTheNameCheck() {
        val seen = ArrayList<String>()
        val asking =
            Manager { chain, engine ->
                seen += engine.handshakeSession.peerHost
                seen += engine.sslParameters.endpointIdentificationAlgorithm
                seen += "${engine.handshakeSession.peerCertificates.contentEquals(chain)}"
            }
        assertIs<SystemTrustVerdict.Trusted>(verdict("anchored.test", chain("app.crt")) { arrayOf(asking) })
        assertEquals(listOf("anchored.test", "HTTPS", "true"), seen)
    }

    @Test
    fun aTrustedChainStillHasToNameTheServer() {
        val accepting = arrayOf<TrustManager>(Manager { _, _ -> })
        assertIs<SystemTrustVerdict.Trusted>(verdict("anchored.test", chain("app.crt")) { accepting })
        assertEquals(ChainFault.NameMismatch, fault(verdict("other.test", chain("app.crt")) { accepting }))
        assertEquals(ChainFault.NameMismatch, fault(verdict("127.0.0.1", chain("app.crt")) { accepting }))
    }

    @Test
    fun aPlainManagerIsAskedAboutTheChainAndTheNameIsHeldToTheCertificate() {
        val said = ArrayList<String>()
        val over = managersOver("app.ca.crt").filterIsInstance<X509TrustManager>().single()
        val plain =
            arrayOf<TrustManager>(
                PlainManager { chain, keyExchange ->
                    said += keyExchange
                    over.checkServerTrusted(chain, keyExchange)
                },
            )
        assertIs<SystemTrustVerdict.Trusted>(verdict("anchored.test", chain("app.crt")) { plain })
        assertEquals(ChainFault.NameMismatch, fault(verdict("other.test", chain("app.crt")) { plain }))
        assertEquals(ChainFault.UntrustedIssuer, fault(verdict("anchored.test", chain("user.crt")) { plain }))
        assertEquals(List(3) { KEY_EXCHANGE }, said)
    }

    /** The manager is let go only after the cancelled caller has ended, so a caller that waited for it would never end. */
    @Test
    fun aCancelledConnectDoesNotWaitForAManagerThatBlocks() {
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocking =
            Manager { _, _ ->
                inside.countDown()
                release.await()
            }
        try {
            recordedBlocking {
                val asked =
                    async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
                        trustManagerJudge(KEY_EXCHANGE, chainAlone) { arrayOf(blocking) }.judge("anchored.test", chain("app.crt"))
                    }
                inside.await()
                assertNotNull(withTimeoutOrNull(10.seconds) { asked.cancelAndJoin() }, "the cancelled check waited for the manager")
            }
        } finally {
            release.countDown()
        }
    }

    /** A manager of the first form there was: a chain and a key exchange, no name. */
    private class PlainManager(
        private val check: (Array<out X509Certificate>, String) -> Unit,
    ) : X509TrustManager {
        override fun checkServerTrusted(
            chain: Array<out X509Certificate>,
            authType: String,
        ) = check(chain, authType)

        override fun checkClientTrusted(
            chain: Array<out X509Certificate>,
            authType: String,
        ) = Unit

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private companion object {
        /** The JDK's own word for TLS 1.3's key exchange, the one its trust manager takes. */
        const val KEY_EXCHANGE = "UNKNOWN"

        val chainAlone = AskPlainManager { manager, chain, keyExchange, _ -> manager.checkServerTrusted(chain, keyExchange) }
    }

    /** A manager whose engine form is [check]; every other form accepts, so one that is asked instead is seen as trust. */
    private class Manager(
        private val check: (Array<out X509Certificate>, SSLEngine) -> Unit,
    ) : X509ExtendedTrustManager() {
        override fun checkServerTrusted(
            chain: Array<out X509Certificate>,
            authType: String,
            engine: SSLEngine,
        ) = check(chain, engine)

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>,
            authType: String,
            socket: Socket,
        ) = Unit

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>,
            authType: String,
        ) = Unit

        override fun checkClientTrusted(
            chain: Array<out X509Certificate>,
            authType: String,
            engine: SSLEngine,
        ) = Unit

        override fun checkClientTrusted(
            chain: Array<out X509Certificate>,
            authType: String,
            socket: Socket,
        ) = Unit

        override fun checkClientTrusted(
            chain: Array<out X509Certificate>,
            authType: String,
        ) = Unit

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
