@file:OptIn(ExperimentalSansIoApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.tls.TlsVersion
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.POLLIN
import platform.posix.poll
import platform.posix.pollfd
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * Why a handshake failed is told from that handshake alone. A session offered for resumption carries the verdict of the connection
 * that made it: a client that checks nothing keeps sessions of servers no root covers, and an alert answering the next hello to the
 * same port is still the peer's alert, not that old verdict.
 */
class LinuxTlsVerdictOfThisHandshakeTests {
    @Test
    fun anAlertAfterAnOfferedSessionIsThePeersAlertOnTls13() = anAlertAfterAnOfferedSessionIsThePeersAlert(TlsVersion.Tls13)

    @Test
    fun anAlertAfterAnOfferedSessionIsThePeersAlertOnTls12() = anAlertAfterAnOfferedSessionIsThePeersAlert(TlsVersion.Tls12)

    private fun anAlertAfterAnOfferedSessionIsThePeersAlert(version: TlsVersion) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val server = startSessionTlsServer(version)
            val trust = TestTrust()
            try {
                // No root covers the server, so the session made here keeps a refusal as its verdict.
                trust.replaceCaFile(UNRELATED_ROOT_PEM)
                assertEquals(HandshakeSeen.Full, trust.handshakeWith(server.port, tls = TlsConfig.Insecure))
                // The session is there and offered: the same port resumes it.
                assertEquals(HandshakeSeen.Resumed, trust.handshakeWith(server.port, tls = TlsConfig.Insecure))
            } finally {
                server.close()
            }
            val peer = RawTcpListener.open(server.port)
            var answered = false
            HandshakeSeam.wait = { fd, _, _ ->
                if (!answered) peer.acceptAndSend(byteArrayOf(0x15, 0x03, 0x03, 0x00, 0x02, 2, 40))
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
            try {
                val failure = assertFailsWith<TransportException> { trust.handshakeWith(peer.port, tls = TlsConfig.Insecure) }.failure
                assertEquals(TlsAlert.HandshakeFailure, assertIs<TlsFault.RefusedByPeer>(failure, failure.description).alert)
            } finally {
                HandshakeSeam.wait = null
                peer.close()
                trust.close()
            }
        }
}
