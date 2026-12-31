@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.DeadlineMeter
import com.ditchoom.testkit.metered
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readCopyOrNull
import com.ditchoom.transport.readString
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.MinimumTlsVersion
import com.ditchoom.transport.tls.PeerCertificates
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.SecureRandom
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A TLS server's behaviours that need a peer this library is not: JSSE's own client, with a key, a name, a protocol range of its
 * own choosing, against certificates generated at test time ([TestKeys]).
 */
class ServerTlsJvmTests {
    /** The library's own deadlines this test armed on the real clock: none may have used over half of itself (a slow machine fails it, not a fast one). */
    private val deadlines = DeadlineMeter()

    @AfterTest
    fun noDeadlineOfTheLibraryUsedOverHalfOfItself() = deadlines.assertWithin("ServerTlsJvmTests")

    private val server = TestKeys.generate()

    private fun runUnit(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = runBlocking(block = block)

    private fun tls(keys: TestKeys = server) = TlsServerConfig.of(keys.pemIdentity())

    /** A JSSE client context trusting [trusting]'s certificate, presenting [presenting]'s when given. */
    private fun jsse(
        trusting: TestKeys,
        presenting: TestKeys? = null,
    ): SSLContext {
        val anchors = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        anchors.setCertificateEntry("server", trusting.certificate)
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(anchors) }
        val keys =
            presenting?.let {
                KeyManagerFactory
                    .getInstance(KeyManagerFactory.getDefaultAlgorithm())
                    .apply {
                        init(it.keyStore(), TestKeys.PASSWORD.toCharArray())
                    }.keyManagers
            }
        return SSLContext.getInstance("TLS").apply { init(keys, trust.trustManagers, SecureRandom()) }
    }

    /** Dials [port] with JSSE; [host] is the name the certificate is checked against. */
    private fun SSLContext.dial(
        port: Int,
        host: String = "localhost",
        protocols: Array<String>? = null,
        name: String? = null,
    ): SSLSocket {
        val plain = Socket(InetAddress.getByName("127.0.0.1"), port)
        val socket = socketFactory.createSocket(plain, host, port, true) as SSLSocket
        socket.soTimeout = 10_000
        val params = socket.sslParameters
        params.endpointIdentificationAlgorithm = "HTTPS"
        if (protocols != null) params.protocols = protocols
        if (name != null) params.serverNames = listOf(SNIHostName(name))
        socket.sslParameters = params
        return socket
    }

    private suspend fun <R> serving(
        tls: TlsServerConfig,
        events: ServerEvents = ServerEvents(),
        handler: suspend TcpConnection.() -> Unit = { echoUntilEnd() },
        block: suspend (port: Int, events: ServerEvents) -> R,
    ): R {
        var result: R? = null
        withTlsServer(
            ServerTlsJvmTests::class,
            tls,
            TransportConfig.Default
                .leaked()
                .metered(deadlines)
                .observe(AllLayers.Info, events.observer),
            handler,
        ) { port ->
            result = block(port, events)
        }
        @Suppress("UNCHECKED_CAST")
        return result as R
    }

    private suspend fun SSLSocket.roundTrip(text: String): String =
        withContext(Dispatchers.IO) {
            startHandshake()
            outputStream.write(text.encodeToByteArray())
            outputStream.flush()
            val got = ByteArray(text.length)
            var n = 0
            while (n < got.size) {
                val r = inputStream.read(got, n, got.size - n)
                check(r >= 0) { "the server ended after $n bytes" }
                n += r
            }
            String(got)
        }

    @Test
    fun aJsseClientIsServedByAPkcs12Identity() =
        runUnit {
            serving(TlsServerConfig.of(server.pkcs12Identity())) { port, _ ->
                jsse(server).dial(port).use { assertEquals("jsse", it.roundTrip("jsse")) }
            }
        }

    @Test
    fun aClientThatChecksTheNameRefusesAServerForAnotherName() =
        runUnit {
            // The certificate names localhost and 127.0.0.1; this client asks for another name.
            serving(tls()) { port, events ->
                val refused = jsse(server).dial(port, host = "wrong.example", name = "wrong.example")
                assertFailsWith<SSLException> { refused.roundTrip("x") }
                refused.close()
                assertIs<HandshakeRefused>(events.next<HandshakeRefused>())
                // The listener took the next client.
                jsse(server).dial(port).use { assertEquals("ok", it.roundTrip("ok")) }
            }
        }

    @Test
    fun aClientThatDoesNotTrustTheServerLeavesTheListenerRunning() =
        runUnit {
            val stranger = TestKeys.generate()
            serving(tls()) { port, events ->
                assertFailsWith<SSLException> { jsse(stranger).dial(port).roundTrip("x") }
                events.next<HandshakeRefused>()
                jsse(server).dial(port).use { assertEquals("ok", it.roundTrip("ok")) }
            }
        }

    @Test
    fun anExpiredCertificateIsRefusedByTheClientAndTheListenerGoesOn() =
        runUnit {
            val (expired, expiredCa) = TestKeys.issued(notBefore = "2020/01/01 00:00:00", validityDays = 30)
            val (valid, validCa) = TestKeys.issued(notBefore = "2020/01/01 00:00:00", validityDays = 365 * 40)
            serving(tls(expired)) { port, events ->
                assertFailsWith<SSLException> { jsse(expiredCa).dial(port).roundTrip("x") }
                events.next<HandshakeRefused>()
                assertFailsWith<SSLException> { jsse(expiredCa).dial(port).roundTrip("y") }
            }
            serving(tls(valid)) { port, _ -> jsse(validCa).dial(port).use { assertEquals("ok", it.roundTrip("ok")) } }
        }

    @Test
    fun aRequiredClientCertificateIsPresentedAndReported() =
        runUnit {
            val client = TestKeys.generate(alias = "client")
            val seen = CompletableDeferred<Tls.Negotiated>()
            serving(tls().withClientAuth(client.trustedAsClient(required = true)), handler = {
                seen.complete(tls as Tls.Negotiated)
                echoUntilEnd()
            }) { port, _ ->
                jsse(server, presenting = client).dial(port).use { assertEquals("mtls", it.roundTrip("mtls")) }
                val peer = withTimeout(10.seconds) { seen.await() }.takePeerCertificates()
                assertIs<PeerCertificates.Presented>(peer)
                assertEquals(1, peer.chain.size)
                val der = peer.chain.single()
                val expected = client.certificate.encoded
                assertContentEquals(expected, ByteArray(der.remaining()) { der[der.position() + it] })
            }
        }

    @Test
    fun aRequiredClientCertificateThatNeverComesRefusesThatConnectionOnly() =
        runUnit {
            val client = TestKeys.generate(alias = "client")
            serving(tls().withClientAuth(client.trustedAsClient(required = true))) { port, events ->
                assertFails { jsse(server).dial(port).roundTrip("x") }
                val refused = events.next<HandshakeRefused>()
                val why = assertIs<TransportFailure.Tls.ClientCertificateRejected>(assertIs<TransportException>(refused.failure).failure)
                assertEquals(PeerCertificateRejection.NoPeerCertificate, why.rejection)
                assertEquals<FailureKind>(FailureKind.notSecure, why.kind)
                jsse(server, presenting = client).dial(port).use { assertEquals("ok", it.roundTrip("ok")) }
            }
        }

    @Test
    fun aClientCertificateNoAnchorTrustsIsRefusedAsAnUntrustedChain() =
        runUnit {
            val trusted = TestKeys.generate(alias = "client")
            val stranger = TestKeys.generate(alias = "stranger")
            serving(tls().withClientAuth(trusted.trustedAsClient(required = true))) { port, events ->
                assertFails { jsse(server, presenting = stranger).dial(port).roundTrip("x") }
                val why =
                    assertIs<TransportFailure.Tls.ClientCertificateRejected>(
                        assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure,
                    )
                val chain = assertIs<PeerCertificateRejection.ChainNotVerified>(why.rejection)
                assertEquals(TrustStoreUsed.SuppliedAnchors, chain.trustStore)
                // A stranger with the anchor's own subject name fails the signature check; one with another name has no issuer.
                assertTrue(chain.verdict.fault in setOf(ChainFault.UntrustedIssuer, ChainFault.Other), "${chain.verdict}")
            }
        }

    /** The two authorities have the same name, so that a JSSE client offers its certificate to a server that asks for the other's. */
    @Test
    fun theAuthorityInTheServersStoreVouchesForNoClient() =
        runUnit {
            val yesterday = "-1d"
            val (own, ownAuthority) = TestKeys.issued(yesterday, validityDays = 30)
            val (known, named) = TestKeys.issued(yesterday, validityDays = 30)
            val store = ByteArrayOutputStream().also { own.keyStore().store(it, TestKeys.PASSWORD.toCharArray()) }.toByteArray()
            val server = TlsServerConfig.of(TlsIdentity.pkcs12(TestKeys.buffer(store), TestKeys.PASSWORD.toCharArray()))
            for (required in listOf(true, false)) {
                serving(server.withClientAuth(named.trustedAsClient(required))) { port, events ->
                    assertFails { jsse(ownAuthority, presenting = own).dial(port).roundTrip("x") }
                    val why =
                        assertIs<TransportFailure.Tls.ClientCertificateRejected>(
                            assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure,
                        )
                    assertIs<PeerCertificateRejection.ChainNotVerified>(why.rejection).let { }
                    jsse(ownAuthority, presenting = known).dial(port).use { assertEquals("ok", it.roundTrip("ok")) }
                }
            }
        }

    @Test
    fun anOptionalClientCertificateMayBeLeftOut() =
        runUnit {
            val client = TestKeys.generate(alias = "client")
            val seen = CompletableDeferred<PeerCertificates>()
            serving(tls().withClientAuth(client.trustedAsClient(required = false)), handler = {
                seen.complete((tls as Tls.Negotiated).takePeerCertificates())
                echoUntilEnd()
            }) { port, _ ->
                jsse(server).dial(port).use { assertEquals("anon", it.roundTrip("anon")) }
                assertEquals(PeerCertificates.Anonymous, withTimeout(10.seconds) { seen.await() })
            }
        }

    @Test
    fun noClientAuthReportsAnAnonymousPeerEvenWhenOneOffersACertificate() =
        runUnit {
            val client = TestKeys.generate(alias = "client")
            val seen = CompletableDeferred<PeerCertificates>()
            serving(tls(), handler = {
                seen.complete((tls as Tls.Negotiated).takePeerCertificates())
                echoUntilEnd()
            }) { port, _ ->
                jsse(server, presenting = client).dial(port).use { assertEquals("n", it.roundTrip("n")) }
                assertEquals(PeerCertificates.Anonymous, withTimeout(10.seconds) { seen.await() })
            }
        }

    @Test
    fun theMinimumVersionRefusesAnOlderClientAndNoOtherConnection() =
        runUnit {
            serving(tls().withMinimumVersion(MinimumTlsVersion.Tls13)) { port, events ->
                assertFailsWith<SSLException> { jsse(server).dial(port, protocols = arrayOf("TLSv1.2")).roundTrip("x") }
                events.next<HandshakeRefused>()
                jsse(server).dial(port, protocols = arrayOf("TLSv1.3")).use { assertEquals("ok", it.roundTrip("ok")) }
            }
        }

    @Test
    fun theDefaultAcceptsTls12() =
        runUnit {
            serving(tls()) { port, _ ->
                jsse(server).dial(port, protocols = arrayOf("TLSv1.2")).use { assertEquals("old", it.roundTrip("old")) }
            }
        }

    @Test
    fun aClientOfferingNoProtocolTheServerPicksIsRefusedWithTheAlpnAlert() =
        runUnit {
            serving(tls().withApplicationProtocols(listOf(ApplicationProtocol("h2")))) { port, events ->
                val client = jsse(server).dial(port)
                client.sslParameters = client.sslParameters.also { it.applicationProtocols = arrayOf("http/1.1") }
                assertFailsWith<SSLException> { client.roundTrip("x") }
                assertIs<TransportFailure.Tls.NoApplicationProtocol>(
                    assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure,
                )
            }
        }

    @Test
    fun aServerCloseReachesAJsseClientAsACleanEnd() =
        runUnit {
            serving(tls(), handler = {
                write { writeText("bye") }.orThrow()
                closeWriteIfPossible()
            }) { port, _ ->
                jsse(server).dial(port).use { socket ->
                    withContext(Dispatchers.IO) {
                        socket.startHandshake()
                        assertEquals("bye", String(socket.inputStream.readNBytes(3)))
                        assertEquals(-1, socket.inputStream.read(), "close_notify reads as the end of the stream")
                    }
                }
            }
        }

    @Test
    fun aJsseClientsCloseNotifyEndsTheServersRead() =
        runUnit {
            val ended = CompletableDeferred<Boolean>()
            serving(tls(), handler = {
                readString(deadline = 10.seconds).let { text -> write { writeText(text) } }.orThrow()
                // The next read is the client's close_notify.
                ended.complete(
                    readCopyOrNull(
                        com.ditchoom.io.Deadline
                            .Within(10.seconds),
                    ) == null,
                )
            }) { port, _ ->
                jsse(server).dial(port).use { socket ->
                    assertEquals("hi", socket.roundTrip("hi"))
                    withContext(Dispatchers.IO) { socket.close() }
                }
                assertTrue(withTimeout(10.seconds) { ended.await() })
            }
        }

    @Test
    fun anIdentityWhoseKeyIsAnotherCertificatesDoesNotBind() =
        runUnit {
            val other = TestKeys.generate()
            val identity =
                TlsIdentity.Pem(
                    TestKeys.buffer(server.certificatePem.encodeToByteArray()),
                    TestKeys.buffer(other.keyPem.encodeToByteArray()),
                )
            assertEquals(TlsIdentityFault.KeyDoesNotMatch, unbindable(TlsServerConfig.of(identity)))
        }

    @Test
    fun aWrongPkcs12PasswordDoesNotBind() =
        runUnit { assertEquals(TlsIdentityFault.WrongPassword, unbindable(TlsServerConfig.of(server.pkcs12Identity("nope")))) }

    @Test
    fun textThatIsNotPemDoesNotBind() =
        runUnit {
            val junk =
                TlsIdentity.Pem(
                    TestKeys.buffer("not a certificate".encodeToByteArray()),
                    TestKeys.buffer("nor a key".encodeToByteArray()),
                )
            assertTrue(unbindable(TlsServerConfig.of(junk)) in setOf(TlsIdentityFault.Unreadable, TlsIdentityFault.Incomplete))
        }

    @Test
    fun theBufferTheIdentityWasReadFromIsLeftWhereItWas() {
        val pem = TestKeys.buffer(server.certificatePem.encodeToByteArray())
        val before = pem.position() to pem.remaining()
        runUnit { serving(TlsServerConfig.of(TlsIdentity.Pem(pem, TestKeys.buffer(server.keyPem.encodeToByteArray())))) { _, _ -> } }
        assertEquals(before, pem.position() to pem.remaining())
    }

    @Test
    fun aSecondConnectionResumesTheFirstsSession() =
        runUnit {
            val resumptions = ArrayList<com.ditchoom.transport.tls.TlsResumption>()
            serving(tls(), handler = {
                resumptions += (tls as Tls.Negotiated).resumption
                echoUntilEnd()
            }) { port, _ ->
                val client =
                    TcpConfig.client(
                        TransportConfig.Default
                            .leaked()
                            .metered(deadlines)
                            .withConnectTimeout(10.seconds),
                        tls = TlsConfig.Insecure,
                    )
                repeat(2) {
                    connectTcp(Dial("127.0.0.1", port), client) {
                        write { writeText("r") }.orThrow()
                        assertEquals("r", readString(deadline = 5.seconds))
                    }.orReturn { error("no connection: $it") }
                }
            }
            assertEquals(2, resumptions.size)
            assertTrue(resumptions[1] != com.ditchoom.transport.tls.TlsResumption.Full, "the second handshake was full: $resumptions")
        }

    private suspend fun unbindable(tls: TlsServerConfig): TlsIdentityFault {
        val why =
            TcpListener.bindLoopback(0, TransportConfig.Default.leaked().metered(deadlines), tls = tls).fold({
                it.stopAccepting()
                error("bound")
            }, { it })
        val reason = assertIs<NotBound.BadSetup.TlsSetup>(why).fault
        return assertIs<TransportFailure.Tls.IdentityUnusable>(reason).fault
    }
}
