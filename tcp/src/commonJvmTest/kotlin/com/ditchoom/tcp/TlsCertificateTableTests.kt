package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.trusttable.CertificateCheckTable
import com.ditchoom.trusttable.TABLE_HOST
import com.ditchoom.trusttable.TableAnswer
import com.ditchoom.trusttable.TableIdentity
import com.ditchoom.trusttable.TrustTableEngine
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.security.KeyFactory
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** TLS over TCP on the JVM and Android in the table of server checks. */
class TlsCertificateTableTests {
    @Test
    fun eachCheckAnswersAsTheTableSaysOverTls13() = tabled { CertificateCheckTable.run(JsseTableEngine("TLSv1.3")) }

    @Test
    fun eachCheckAnswersAsTheTableSaysOverTls12() = tabled { CertificateCheckTable.run(JsseTableEngine("TLSv1.2")) }

    @Test
    fun noSessionCrossesTwoChecksOverTls13() = tabled { CertificateCheckTable.runEveryPair(JsseTableEngine("TLSv1.3")) }

    @Test
    fun noSessionCrossesTwoChecksOverTls12() = tabled { CertificateCheckTable.runEveryPair(JsseTableEngine("TLSv1.2")) }

    /** A false server learns nothing of who the client is, whatever part of the check refuses it. */
    @Test
    fun aServerThatAnyCheckRefusesNeverSeesTheClientsCertificate() =
        tabled {
            for (version in listOf("TLSv1.2", "TLSv1.3")) {
                val engine = JsseTableEngine(version, presentsAClientCertificate = true)
                val answers = runCatching { CertificateCheckTable.run(engine) }
                assertTrue(engine.opened.get() > 0, "the control: some servers pass")
                assertEquals(engine.opened.get(), engine.clientCertificatesSeen.get(), "over $version only the servers that passed saw it")
                answers.getOrThrow()
            }
        }

    private fun tabled(block: suspend () -> Unit) =
        runTestNoTimeSkipping(timeout = 5.minutes) {
            // The host tests of Android compile against an android.jar without code: nobody there says which path was checked.
            if (onHostWithAndroidStubs) {
                recordSkip(
                    TlsCertificateTableTests::class,
                    SkipReason.HostBehaviourDiffers("android.jar's X509TrustManagerExtensions is a stub; the JVM and a device run this"),
                    SkipGate.HostCannotProvideIt("X509TrustManagerExtensions"),
                )
                return@runTestNoTimeSkipping
            }
            block()
        }

    private val onHostWithAndroidStubs: Boolean =
        // swallowed-cause-ok: a class that is not there is the answer
        !onAndroidRuntime && runCatching { Class.forName("android.net.http.X509TrustManagerExtensions") }.isSuccess
}

/** JSSE servers that send any list of certificates, linked or not. They resume sessions. */
internal class JsseTableEngine(
    private val version: String,
    private val presentsAClientCertificate: Boolean = false,
) : TrustTableEngine {
    val opened = AtomicInteger()
    val clientCertificatesSeen = AtomicInteger()

    private val clients =
        object : X509TrustManager {
            override fun checkClientTrusted(
                chain: Array<out X509Certificate>,
                authType: String,
            ) {
                clientCertificatesSeen.incrementAndGet()
            }

            override fun checkServerTrusted(
                chain: Array<out X509Certificate>,
                authType: String,
            ) = Unit

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

    override suspend fun serving(
        identity: TableIdentity,
        block: suspend (port: Int) -> Unit,
    ) {
        val context = SSLContext.getInstance("TLS")
        context.init(arrayOf(SendsAll(identity)), arrayOf<TrustManager>(clients), null)
        val listener = context.serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        listener.enabledProtocols = arrayOf(version)
        listener.wantClientAuth = presentsAClientCertificate
        thread(isDaemon = true, name = "table-tls-server") {
            while (true) {
                val peer =
                    try {
                        listener.accept() as SSLSocket
                    } catch (_: SocketException) {
                        break
                    }
                try {
                    peer.use { if (it.inputStream.read() >= 0) it.outputStream.write('k'.code) }
                } catch (_: IOException) {
                    // The client refused; the test asserts on its side.
                }
            }
        }
        try {
            block(listener.localPort)
        } finally {
            listener.close()
        }
    }

    override suspend fun dial(
        port: Int,
        check: CertificateCheck,
    ): TableAnswer {
        val tls = TlsConfig.Default.withCertificateCheck(check)
        val config = anyNameIsLoopback(if (presentsAClientCertificate) tls.withClientIdentity(testServerIdentity()) else tls)
        // A byte each way, so that the ticket of TLS 1.3 has come, and the server is past the client's certificate.
        return connectTcp(Dial(TABLE_HOST, port), config) {
            write { writeText("h") }.orThrow()
            check(readString(deadline = 10.seconds) == "k")
        }.fold({
            opened.incrementAndGet()
            TableAnswer.Opens
        }, { if (it is Untrusted) TableAnswer.of(it.why) else fail("$check: $it") })
    }

    private class SendsAll(
        identity: TableIdentity,
    ) : X509ExtendedKeyManager() {
        private val chain =
            CertificateFactory
                .getInstance("X.509")
                .generateCertificates(identity.chainPem.byteInputStream())
                .map { it as X509Certificate }
                .toTypedArray()
        private val key =
            KeyFactory.getInstance("EC").generatePrivate(
                PKCS8EncodedKeySpec(
                    Base64.getMimeDecoder().decode(
                        identity.keyPem
                            .lines()
                            .filterNot { it.startsWith("-----") }
                            .joinToString(""),
                    ),
                ),
            )

        override fun getCertificateChain(alias: String): Array<X509Certificate> = chain

        override fun getPrivateKey(alias: String): PrivateKey = key

        override fun chooseEngineServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?,
        ): String? = "server".takeIf { keyType.orEmpty().startsWith("EC") }

        override fun chooseServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String? = "server".takeIf { keyType.orEmpty().startsWith("EC") }

        override fun getServerAliases(
            keyType: String?,
            issuers: Array<out Principal>?,
        ): Array<String> = arrayOf("server")

        override fun chooseClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String? = null

        override fun getClientAliases(
            keyType: String?,
            issuers: Array<out Principal>?,
        ): Array<String>? = null
    }
}
