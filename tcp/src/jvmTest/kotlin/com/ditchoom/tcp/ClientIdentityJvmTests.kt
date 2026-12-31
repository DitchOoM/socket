@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.DeadlineMeter
import com.ditchoom.testkit.metered
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import com.ditchoom.transport.tls.PeerCertificates
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * Mutual TLS from this library's own client ([TlsConfig.withClientIdentity]) against this library's own server with
 * [com.ditchoom.transport.tls.ClientAuth.Required]: the server accepts the client that presents its certificate and refuses the
 * one that presents none.
 */
class ClientIdentityJvmTests {
    /** The library's own deadlines this test armed on the real clock: none may have used over half of itself (a slow machine fails it, not a fast one). */
    private val deadlines = DeadlineMeter()

    @AfterTest
    fun noDeadlineOfTheLibraryUsedOverHalfOfItself() = deadlines.assertWithin("ClientIdentityJvmTests")

    private val server = TestKeys.generate()
    private val clientKeys = TestKeys.generate(alias = "client")

    private fun tls() = TlsServerConfig.of(server.pemIdentity()).withClientAuth(clientKeys.trustedAsClient(required = true))

    private fun config(tls: TlsConfig) = TcpConfig.client(TransportConfig.Default.leaked().metered(deadlines), tls = tls)

    @Test
    fun aServerRequiringACertificateAcceptsAClientThatPresentsItsIdentity() =
        runBlocking {
            val seen = CompletableDeferred<PeerCertificates>()
            withTlsServer(ClientIdentityJvmTests::class, tls(), handler = {
                seen.complete((this.tls as Tls.Negotiated).takePeerCertificates())
                echoUntilEnd()
            }) { port ->
                connectTcp(Dial("127.0.0.1", port), config(TlsConfig.Insecure.withClientIdentity(clientKeys.pemIdentity()))) {
                    write { writeText("mtls") }.orThrow()
                    assertEquals("mtls", readString(deadline = 5.seconds))
                }.orReturn { error("no connection: $it") }
                val peer = assertIs<PeerCertificates.Presented>(withTimeout(10.seconds) { seen.await() })
                val der = peer.chain.single()
                assertEquals(clientKeys.certificate.encoded.toList(), List(der.remaining()) { der[der.position() + it] })
            }
        }

    @Test
    fun aPkcs12ClientIdentityIsPresentedToo() =
        runBlocking {
            withTlsServer(ClientIdentityJvmTests::class, tls()) { port ->
                connectTcp(Dial("127.0.0.1", port), config(TlsConfig.Insecure.withClientIdentity(clientKeys.pkcs12Identity()))) {
                    write { writeText("p12") }.orThrow()
                    assertEquals("p12", readString(deadline = 5.seconds))
                }.orReturn { error("no connection: $it") }
            }
        }

    @Test
    fun aServerRequiringACertificateRefusesAClientThatPresentsNone() =
        runBlocking {
            val events = ServerEvents()
            withTlsServer(
                ClientIdentityJvmTests::class,
                tls(),
                TransportConfig.Default
                    .leaked()
                    .metered(deadlines)
                    .observe(AllLayers.Info, events.observer),
            ) { port ->
                // TLS 1.3 completes the client's handshake before the server's verdict arrives: the refusal reaches the client on
                // its first read, and the server's observer hears it whatever the client saw.
                assertFails {
                    connectTcp(Dial("127.0.0.1", port), config(TlsConfig.Insecure)) {
                        write { writeText("x") }.orThrow()
                        readString(deadline = 5.seconds)
                    }.orReturn { error("no connection: $it") }
                }
                val why =
                    assertIs<TransportFailure.Tls.ClientCertificateRejected>(
                        assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure,
                    )
                assertEquals(PeerCertificateRejection.NoPeerCertificate, why.rejection)
            }
        }

    @Test
    fun anIdentityThatCannotBeReadFailsTheConnectWithATypedReason() =
        runBlocking {
            val junk = TestKeys.buffer("not a certificate".encodeToByteArray())
            val bad = TlsIdentity.pem(junk, TestKeys.buffer(clientKeys.keyPem.encodeToByteArray()))
            withTlsServer(ClientIdentityJvmTests::class, tls()) { port ->
                val failure =
                    connectTcp(
                        Dial("127.0.0.1", port),
                        config(TlsConfig.Insecure.withClientIdentity(bad)),
                    ) { }
                        .fold({ null }, { it })
                val reason = assertIs<NotOpened.BadSetup.TlsSetup>(failure).fault
                assertIs<TransportFailure.Tls.IdentityUnusable>(reason)
            }
        }
}
