@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.ClientCertificateRejectedException
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PeerCertificates
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.Tls
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TlsIdentity
import com.ditchoom.transport.TlsServerConfig
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.readString
import com.ditchoom.transport.writeString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * Mutual TLS from this library's own client ([TlsConfig.withClientIdentity]) against this library's own server with
 * [com.ditchoom.transport.ClientAuth.Required]: the server accepts the client that presents its certificate and refuses the
 * one that presents none.
 */
class ClientIdentityJvmTests {
    private val server = TestKeys.generate()
    private val clientKeys = TestKeys.generate(alias = "client")

    private fun tls() = TlsServerConfig.of(server.pemIdentity()).withClientAuth(clientKeys.trustedAsClient(required = true))

    private fun config(tls: TlsConfig) = TransportConfig.Default.leaked().withTls(tls)

    @Test
    fun aServerRequiringACertificateAcceptsAClientThatPresentsItsIdentity() =
        runBlocking {
            val seen = CompletableDeferred<PeerCertificates>()
            withTlsServer(ClientIdentityJvmTests::class, tls(), handler = {
                seen.complete((this.tls as Tls.Negotiated).peerCertificates)
                echoUntilEnd()
            }) { port ->
                TcpConnection
                    .connect("127.0.0.1", port, config(TlsConfig.Insecure.withClientIdentity(clientKeys.pemIdentity()))) {
                        writeString("mtls")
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
                TcpConnection
                    .connect("127.0.0.1", port, config(TlsConfig.Insecure.withClientIdentity(clientKeys.pkcs12Identity()))) {
                        writeString("p12")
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
                TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer),
            ) { port ->
                // TLS 1.3 completes the client's handshake before the server's verdict arrives: the refusal reaches the client on
                // its first read, and the server's observer hears it whatever the client saw.
                assertFails {
                    TcpConnection
                        .connect("127.0.0.1", port, config(TlsConfig.Insecure)) {
                            writeString("x")
                            readString(deadline = 5.seconds)
                        }.orReturn { error("no connection: $it") }
                }
                val why = assertIs<ClientCertificateRejectedException>(events.next<HandshakeRefused>().failure)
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
                    TcpConnection
                        .connect(
                            "127.0.0.1",
                            port,
                            config(TlsConfig.Insecure.withClientIdentity(bad)),
                        ) { }
                        .fold({ null }, { it })
                val reason = assertIs<Unreachable>(failure).why
                assertIs<ConnectionFailureReason.TlsIdentityUnusable>(reason)
            }
        }
}
