package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicClientIdentity
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.tls.TlsIdentity
import org.junit.Assume.assumeTrue
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.spec.InvalidKeySpecException
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A server takes a PKCS#12 store, made here by the JDK, and names what is wrong with one it cannot use; so with a key of another certificate. */
class Pkcs12IdentityTests {
    private val clock = RealClock(RealTime.LoopbackSocket)

    private fun key(certificate: TestCertificate): PrivateKey {
        val text = File(coreCertPath(certificate.key)).readLines().filterNot { it.startsWith("-----") }.joinToString("")
        val algorithm = if (certificate == TestCertificate.Rsa2048) "RSA" else "EC"
        return KeyFactory.getInstance(algorithm).generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(text)))
    }

    private fun store(
        password: String,
        chain: TestCertificate = TestCertificate.EcdsaP256,
        fill: KeyStore.() -> Unit = {
            val certificates =
                File(
                    coreCertPath(chain.chain),
                ).inputStream().use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
            setKeyEntry("server", key(chain), password.toCharArray(), certificates.toTypedArray())
        },
    ): ByteArray {
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        store.fill()
        return ByteArrayOutputStream().also { store.store(it, password.toCharArray()) }.toByteArray()
    }

    private fun identity(
        store: ByteArray,
        password: String,
    ) = TlsIdentity.pkcs12(BufferFactory.Default.wrap(store), password.toCharArray())

    private suspend fun refusal(identity: TlsIdentity): QuicRefusal {
        val serve =
            serveQuicOnCore(
                BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                QuicTlsConfig.of(identity),
                QuicServerOptions.Default,
                memory = leakedMemory(),
            ) { }
        return assertIs<QuicServe.Refused>(serve).refusal
    }

    private suspend fun serves(password: String) =
        withCoreServer(
            clock,
            tls = QuicTlsConfig.of(identity(store(password), password)),
            onConnection = { it.settledPublic() },
        ) { server ->
            connectCore(clock, server.port, loops = clock.loops).connection.close(QuicError.NoError)
        }

    /** Older JDKs write no store with such a password (their PBE key takes ASCII only), so there is none to serve there. */
    private fun assumeTheJdkMakesStoresOutsideAscii() {
        try {
            SecretKeyFactory.getInstance("PBE").generateSecret(PBEKeySpec("\u00e4".toCharArray()))
        } catch (asciiOnly: InvalidKeySpecException) {
            val jdk = Runtime.version().feature()
            recordSkip(
                Pkcs12IdentityTests::class,
                SkipReason.HostBehaviourDiffers("JDK $jdk makes no PKCS#12 store with a password outside ASCII: $asciiOnly"),
                SkipGate.HostCannotProvideIt("a JDK whose PBE key takes a password outside ASCII"),
            )
            assumeTrue("JDK $jdk makes no such store", false)
        }
    }

    @Test
    fun aStoreIsServed() = recordedBlocking { serves("correct horse") }

    @Test
    fun aClientImportSurvivesItsCallersStoreAndPasswordBeingWiped() =
        recordedBlocking {
            val memory = leakedMemory()
            val bytes = store("correct horse")
            val password = "correct horse".toCharArray()
            val presented = QuicClientIdentity.Presents(TlsIdentity.pkcs12(BufferFactory.Default.wrap(bytes), password))
            val api = platformQuicheApi()
            val config = api.configNew(1)
            try {
                val loan = assertIs<ClientIdentityLoan.Presenting>(ClientIdentityLoan.of(presented, memory))
                try {
                    bytes.fill(0)
                    password.fill('\u0000')
                    loan.install(api, config, memory)
                } finally {
                    loan.finish()
                }
            } finally {
                api.configFree(config)
            }
        }

    /** Two and three bytes a character: the password is encoded here, not by the platform. */
    @Test
    fun aPasswordOutsideAsciiOpensItsStore() =
        recordedBlocking {
            assumeTheJdkMakesStoresOutsideAscii()
            serves("p\u00e4ss\u20acw")
        }

    /** A PKCS#12 store's check takes a password of two bytes a character, and BoringSSL refuses one that needs a surrogate pair for it. */
    @Test
    fun aPasswordWithASurrogatePairIsRefusedAndNotCutShort() =
        recordedBlocking {
            assumeTheJdkMakesStoresOutsideAscii()
            val password = "w\ud83d\ude00rd"
            assertEquals<QuicRefusal>(QuicRefusal.Identity(TlsIdentityFault.WrongPassword), refusal(identity(store(password), password)))
        }

    @Test
    fun aWrongPasswordIsNamed() =
        recordedBlocking {
            assertEquals<QuicRefusal>(QuicRefusal.Identity(TlsIdentityFault.WrongPassword), refusal(identity(store("right"), "wrong")))
        }

    /** C reads a password up to its first NUL: "right" and what follows it would be "right". */
    @Test
    fun aPasswordWithANulIsNotTheOneBeforeIt() =
        recordedBlocking {
            assertEquals<QuicRefusal>(
                QuicRefusal.Identity(TlsIdentityFault.WrongPassword),
                refusal(identity(store("right"), "right\u0000wrong")),
            )
        }

    @Test
    fun aStoreWithNoKeyIsIncomplete() =
        recordedBlocking {
            val certificate =
                File(
                    coreCertPath(TestCertificate.EcdsaP256.chain),
                ).inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
            val onlyTrusted = store("password") { setCertificateEntry("authority", certificate) }
            assertEquals<QuicRefusal>(QuicRefusal.Identity(TlsIdentityFault.Incomplete), refusal(identity(onlyTrusted, "password")))
        }

    @Test
    fun aKeyThatIsNotTheChainsKeyIsNamedAsAMismatch() =
        recordedBlocking {
            val chain = assertIs<TlsIdentity.Pem>(coreTlsConfig(TestCertificate.EcdsaP256).identity).chain
            val other = assertIs<TlsIdentity.Pem>(coreTlsConfig(TestCertificate.Rsa2048).identity).privateKey
            assertEquals<QuicRefusal>(QuicRefusal.Identity(TlsIdentityFault.KeyDoesNotMatch), refusal(TlsIdentity.pem(chain, other)))
        }
}
