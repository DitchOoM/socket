@file:OptIn(ExperimentalSansIoApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.retry
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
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
            Row(80, "internal_error (80)", TlsFault.RefusedByPeer::class, Retry.Soon),
            Row(116, "certificate_required (116)", TlsFault.RefusedByPeer::class, Retry.NotAsIs),
        )

    @Test
    fun aServersAlertInTheHandshakeSaysWhatItsNumberSays() =
        runTestNoTimeSkipping {
            for (row in rows) {
                val failure: TransportFailure = answeredWith(byteArrayOf(0x15, 0x03, 0x03, 0x00, 0x02, 2, row.alert.toByte()))
                assertIs<TlsFault>(failure, row.name)
                assertEquals<KClass<*>>(row.type, failure::class, "${row.name}: ${failure.description}")
                assertEquals<Retry>(row.retry, failure.kind.retry, row.name)
                assertTrue(row.name in failure.description, failure.description)
            }
        }

    private suspend fun answeredWith(record: ByteArray): TransportFailure {
        val peer = RawTcpListener.open()
        val answer = CoroutineScope(Dispatchers.IO).async { peer.acceptAndSend(record) }
        try {
            val config = TcpConfig.client(TransportConfig.Default.leaked(), tls = TlsConfig.Insecure)
            val refused =
                TcpConnection.connect(Dial("127.0.0.1", peer.port), config).fold<Failure>({
                    it.closeInBackground()
                    error("connected")
                }, { it })
            // The dial is of the kind of its fault.
            val dial = assertIs<NotOpened>(refused, "the dial's answer: $refused")
            val fault = checkNotNull(dial.tlsFault) { "the dial's answer holds no TLS fault: $dial" }
            assertEquals(fault.kind, dial.kind)
            return fault
        } finally {
            answer.await()
            peer.close()
        }
    }

    /** Every byte is an alert: BoringSSL has a reason for each, and each comes out as the refusal of the peer with that number. */
    @Test
    fun everyAlertByteComesOutAsTheSameRefusal() =
        runTestNoTimeSkipping {
            for (number in 1..255) {
                if (number == 120) continue
                val failure: TransportFailure = answeredWith(byteArrayOf(0x15, 0x03, 0x03, 0x00, 0x02, 2, number.toByte()))
                val refused = assertIs<TlsFault.RefusedByPeer>(failure, "alert $number: ${failure.description}")
                assertEquals(TlsAlert(number), refused.alert, "alert $number")
                assertEquals<Retry>(TlsAlert(number).kindIn(TlsIoPhase.Handshake).retry, failure.kind.retry, "alert $number")
            }
        }
}
