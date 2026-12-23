@file:OptIn(ExperimentalSansIoApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureFacts.Retry
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.test.runTest
import platform.posix.POLLIN
import platform.posix.poll
import platform.posix.pollfd
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A server's fatal alert comes to the same type and the same promise about trying again over OpenSSL as over the JVM's engines: by
 * its number. The server is a bare socket whose whole answer to the ClientHello is the alert. A row of each kind; the whole table is
 * the common one, which `TlsAlertOutcomeTests` goes through.
 */
class LinuxTlsAlertOutcomeTests {
    private class Row(
        val alert: Int,
        val name: String,
        val type: KClass<out TlsFault>,
        val retry: Retry,
    )

    private val rows =
        listOf(
            Row(42, "bad_certificate (42)", TlsFault.RefusedByPeer::class, Retry.NotAsIs),
            Row(70, "protocol_version (70)", TlsFault.RefusedByPeer::class, Retry.NotAsIs),
            Row(80, "internal_error (80)", TlsFault.RefusedByPeer::class, Retry.Transient),
            Row(116, "certificate_required (116)", TlsFault.RefusedByPeer::class, Retry.NotAsIs),
        )

    @Test
    fun aServersAlertInTheHandshakeSaysWhatItsNumberSays() =
        runTest {
            for (row in rows) {
                val failure: TransportFailure = answeredWith(byteArrayOf(0x15, 0x03, 0x03, 0x00, 0x02, 2, row.alert.toByte()))
                assertIs<TlsFault>(failure, row.name)
                assertEquals<KClass<*>>(row.type, failure::class, "${row.name}: ${failure.description}")
                assertEquals<Retry>(row.retry, failure.retry, row.name)
                assertTrue(row.name in failure.description, failure.description)
            }
        }

    private suspend fun answeredWith(record: ByteArray): TransportFailure {
        val peer = RawTcpListener.open()
        var answered = false
        try {
            HandshakeSeam.wait = { fd, _, _ ->
                // The client's first wait for the server: it goes on once the answer has arrived.
                if (!answered) peer.acceptAndSend(record)
                answered = true
                memScoped {
                    val readable = alloc<pollfd>()
                    readable.fd = fd
                    readable.events = POLLIN.toShort()
                    // A hang guard, not a measured wait: loopback delivers inside the send.
                    check(poll(readable.ptr, 1u, 5_000) == 1) { "the answer never arrived" }
                }
                false
            }
            val config = TcpConfig.client(TransportConfig.Default.leaked(), tls = TlsConfig.Insecure)
            val refused =
                TcpConnection.connect(Dial("127.0.0.1", peer.port), config).fold<Failure>({
                    it.close()
                    error("connected")
                }, { it })
            // What the dial says of trying again is what the fault says.
            return assertIs<Unreachable>(refused, "the dial's answer: $refused").also { assertEquals(it.why.retry, it.retry) }.why
        } finally {
            HandshakeSeam.wait = null
            peer.close()
        }
    }

    /** Every byte is an alert: BoringSSL has a reason for each, and each comes out as the refusal of the peer with that number. */
    @Test
    fun everyAlertByteComesOutAsTheSameRefusal() =
        runTest {
            for (number in 1..255) {
                if (number == 120) continue
                val failure: TransportFailure = answeredWith(byteArrayOf(0x15, 0x03, 0x03, 0x00, 0x02, 2, number.toByte()))
                val refused = assertIs<TlsFault.RefusedByPeer>(failure, "alert $number: ${failure.description}")
                assertEquals(TlsAlert(number), refused.alert, "alert $number")
                assertEquals<Retry>(TlsAlert(number).retryAfter(TlsIoPhase.Handshake), failure.retry, "alert $number")
            }
        }
}
