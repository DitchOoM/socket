@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.retry
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readCopyOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A server that answers the client's hello with one fatal alert: on every platform the dial ends in [TlsFault.RefusedByPeer] with that
 * alert as a number, and trying again is what the one table (`TlsAlert.kindIn`) says, the same as QUIC says of the same alert.
 * The class of the exception an engine puts around an alert decides nothing.
 */
class TlsAlertContractTests {
    private class Row(
        val alert: Int,
        /** What the peer meant, for the failure message of a row that fails. */
        val meaning: String,
        val retry: Retry,
    )

    // bad_certificate (42) and certificate_required (116) are not rows here: Network.framework folds the first into the status of its own
    // chain check and reports the second as certificate_unknown (AppleTlsAlertFoldingTests); the platforms that name the
    // numbers have them in their own tests.
    private val rows =
        listOf(
            Row(48, "unknown CA", Retry.NotAsIs),
            Row(45, "expired certificate", Retry.NotAsIs),
            Row(70, "protocol version", Retry.NotAsIs),
            Row(40, "handshake failure", Retry.NotAsIs),
            Row(80, "internal error of the peer", Retry.Soon),
        )

    @Test
    fun aPeersAlertIsTypedByItsNumberWithTheTablesAdvice() =
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            for (row in rows) {
                val refused = assertIs<Unreachable>(dialToAServerAnsweringWith(row.alert), row.meaning)
                val fault = assertIs<TlsFault.RefusedByPeer>(refused.why, "${row.meaning}: ${refused.why}")
                assertEquals(TlsAlert(row.alert), fault.alert, row.meaning)
                assertEquals<Retry>(row.retry, fault.kind.retry, row.meaning)
                // What the dial says of trying again is what the fault says.
                assertEquals<Retry>(row.retry, refused.kind.retry, row.meaning)
            }
        }
}

/** The dial of a client with TLS to a plain server that answers the client's hello with one fatal [alert] and closes. */
internal suspend fun dialToAServerAnsweringWith(
    alert: Int,
    tls: TlsConfig = TlsConfig.Insecure,
): Failure = dialToAPlainServer(tls) { alertRecord(alert) }

/** The dial of a client with TLS to a plain server that answers the client's hello with what [answer] writes, and closes. */
internal suspend fun dialToAPlainServer(
    tls: TlsConfig,
    answer: WriteBuffer.() -> Unit,
): Failure {
    val server = PlatformTcpListener.allocate(TcpConfig.server(TransportConfig.Default.leaked(), tls = ServerTls.Plaintext))
    try {
        val accepted = server.bindLoopback()
        val client = TcpConfig.client(TransportConfig.Default.leaked().withConnectTimeout(10.seconds), tls = tls)
        return coroutineScope {
            val peer =
                async {
                    val connection = withTimeout(20.seconds) { accepted.first() }
                    try {
                        // The hello is read first, so closing leaves nothing unread to turn the close into a reset.
                        connection.readCopyOrNull(Deadline.UntilClosed)
                        connection.write { answer() }.orThrow()
                    } finally {
                        connection.close()
                    }
                }
            val refused =
                TcpConnection.connect(Dial(LOOPBACK_V4, server.port()), client).fold<Failure>({
                    it.close()
                    error("connected to a server that speaks no TLS")
                }, { it })
            peer.await()
            refused
        }
    } finally {
        server.close()
    }
}

/** The five bytes of a TLS record header for a fatal alert, and its two: level 2 (fatal) and [alert]. */
private fun WriteBuffer.alertRecord(alert: Int) {
    for (b in intArrayOf(0x15, 0x03, 0x03, 0x00, 0x02, 0x02, alert)) writeByte(b.toByte())
}
