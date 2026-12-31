@file:OptIn(ExperimentalSansIoApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.retry
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.linux.ERR_LIB_SSL
import com.ditchoom.tcp.linux.ERR_clear_error
import com.ditchoom.tcp.linux.ERR_put_error
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.HeardAlert
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.PeerProof
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TlsLoss
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.TrustedRoots
import kotlinx.cinterop.convert
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * What OpenSSL says of a peer's alert comes to the same type as over the JVM's engines, on the three paths that read it off the
 * error queue: an open connection's read and write ([openFault]) and the server's handshake ([LinuxTlsEnd.Server.refusal]).
 * A fatal alert reaches OpenSSL as the reason 1000 plus its number.
 */
class LinuxTlsOpenAlertTests {
    private fun queued(reason: Int) {
        ERR_clear_error()
        ERR_put_error(ERR_LIB_SSL.convert(), 0, reason, "LinuxTlsOpenAlertTests", 0.convert())
    }

    /** An alert on the queue, read or written, is the peer's alert by its number: bad_certificate says that the same call fails again. */
    @Test
    fun anAlertOnTheQueueOfAnOpenConnectionSaysWhatItsNumberSays() {
        for (phase in listOf(TlsIoPhase.Read, TlsIoPhase.Write)) {
            queued(ALERT_REASON_OFFSET + 42)
            val heard = openFault(phase, PeerProof.Made)
            assertEquals(TlsAlert.BadCertificate, assertIs<TlsFault.RefusedByPeer>(heard, "$phase: $heard").alert)
            assertEquals(phase, heard.phase, "$phase")
            assertEquals<Retry>(Retry.NotAsIs, heard.kind.retry, "$phase")
            // Every byte comes out with its number, and only one about our certificate says that the next connection ends the same way.
            for (number in 1..255) {
                queued(ALERT_REASON_OFFSET + number)
                val fault = assertIs<TlsFault.RefusedByPeer>(openFault(phase, PeerProof.Made), "alert $number, $phase")
                assertEquals(TlsFault.RefusedByPeer(TlsAlert(number), phase, PeerProof.Made), fault)
                val forGood = number in setOf(42, 43, 44, 45, 46, 48, 49, 116)
                assertEquals<Retry>(if (forGood) Retry.NotAsIs else Retry.Soon, fault.kind.retry, "alert $number, $phase")
            }
            // No alert: the phase is the one that failed.
            queued(1)
            assertEquals(phase, assertIs<TlsFault.IoFailed>(openFault(phase, PeerProof.Made)).phase)
        }
        ERR_clear_error()
    }

    /** A TLS 1.3 server that requires a client certificate answers a connected client without one with certificate_required, on its first read. */
    @Test
    fun aReadThatMeetsTheServersAlertIsToldByItsNumber() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val trust =
                TrustedRoots
                    .only(
                        BufferFactory.Default.wrap(LinuxTestIdentities.CLIENT_CERT_PEM.encodeToByteArray()),
                    ).getOrElse { fail("$it") }
            withTlsServer(LinuxTlsOpenAlertTests::class, testServerTls().withClientAuth(ClientAuth.Required(trust))) { port ->
                val client =
                    EpollTcpClientConnection(
                        TcpConfig.client(TransportConfig.Default.leaked(), tls = TlsConfig.Insecure),
                        NetworkBinding.DefaultRoute,
                    )
                client.open(Dial("127.0.0.1", port))
                try {
                    val ended = client.read(Deadline.Within(5.seconds)) { skip() }.fold({ error("read data") }, { it })
                    val heard = TlsLoss.alertOf(assertIs<End.Lost>(ended, "$ended").why)
                    assertEquals(TlsAlert.CertificateRequired, assertIs<HeardAlert.Told>(heard, "$heard").alert)
                } finally {
                    client.close()
                }
            }
        }

    /** A client that answers the server's first flight with a fatal alert: the server's refusal is that alert, not a plain failure. */
    @Test
    fun aServerWhoseClientSendsAnAlertIsToldByItsNumber() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val events = ServerEvents()
            withTlsServer(
                LinuxTlsOpenAlertTests::class,
                config = TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer),
            ) { port ->
                val peer = connectRawTcpPeer(port)
                try {
                    peer.write(byteArrayOf(0x15, 0x03, 0x03, 0x00, 0x02, 2, 42))
                    val refusal = assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure
                    assertEquals(TlsAlert.BadCertificate, assertIs<TlsFault.RefusedByPeer>(refusal, refusal.description).alert)
                    assertEquals<Retry>(Retry.NotAsIs, refusal.kind.retry)
                } finally {
                    peer.close()
                }
            }
        }

    private companion object {
        const val ALERT_REASON_OFFSET = 1000
    }
}
