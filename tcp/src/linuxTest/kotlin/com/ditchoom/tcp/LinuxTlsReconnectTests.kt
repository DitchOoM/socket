@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.transport.CertificateCheck
import com.ditchoom.transport.HostnameCheck
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.ServerCertificateRejectedException
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TlsVersion
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/** [TlsReconnectTests] under a system trust the test changes. */
class LinuxTlsReconnectTests {
    @Test
    fun aCheckedConnectionResumesOnTls13() = aCheckedConnectionResumes(TlsVersion.Tls13)

    @Test
    fun aCheckedConnectionResumesOnTls12() = aCheckedConnectionResumes(TlsVersion.Tls12)

    private fun aCheckedConnectionResumes(version: TlsVersion) =
        trusting(version) { server, trust ->
            val seen = List(4) { trust.handshakeWith(server.port) }
            assertEquals(listOf(HandshakeSeen.Full, HandshakeSeen.Resumed, HandshakeSeen.Resumed, HandshakeSeen.Resumed), seen)
        }

    @Test
    fun aSessionIsNotResumedOnceTheCaFileChangedOnTls13() = aSessionIsNotResumedOnceTheCaFileChanged(TlsVersion.Tls13)

    @Test
    fun aSessionIsNotResumedOnceTheCaFileChangedOnTls12() = aSessionIsNotResumedOnceTheCaFileChanged(TlsVersion.Tls12)

    private fun aSessionIsNotResumedOnceTheCaFileChanged(version: TlsVersion) =
        trusting(version) { server, trust ->
            trust.handshakeWith(server.port)
            trust.replaceCaFile(UNRELATED_ROOT_PEM)
            assertFailsWith<ServerCertificateRejectedException> { trust.handshakeWith(server.port) }
        }

    /** A session of a connection that did not check the name is no use to one that does, whose name the certificate lacks. */
    @Test
    fun theNameIsCheckedWhenTheSessionsConnectionDidNotCheckIt() =
        trusting(TlsVersion.Tls13) { server, trust ->
            val anyName = TlsConfig.Default.withCertificateCheck(CertificateCheck.Required(HostnameCheck.Skipped))
            assertEquals(HandshakeSeen.Full, trust.handshakeWith(server.port, "other.test", anyName))
            assertEquals(HandshakeSeen.Resumed, trust.handshakeWith(server.port, "other.test", anyName))
            assertFailsWith<ServerCertificateRejectedException> { trust.handshakeWith(server.port, "other.test") }
        }

    @Test
    fun aSessionIsNotOfferedToAnotherName() =
        trusting(TlsVersion.Tls13) { server, trust ->
            trust.handshakeWith(server.port, "localhost")
            assertFailsWith<ServerCertificateRejectedException> { trust.handshakeWith(server.port, "other.test") }
        }

    @Test
    fun aDroppedContextIsFreedByItsLastHolder() =
        trusting(TlsVersion.Tls13) { _, trust ->
            val before = trust.contexts.of(TlsConfig.Default)
            val again = trust.contexts.of(TlsConfig.Default)
            assertSame(before, again)
            again.release()
            trust.replaceCaFile(UNRELATED_ROOT_PEM)
            val after = trust.contexts.of(TlsConfig.Default)
            assertNotSame(before, after)
            after.release()
            before.release()
            assertFalse(before.hold(), "its last holder left")
        }

    /** A connect cancelled in its handshake lets go of its context: only this test's hold is left. */
    @Suppress("DEPRECATION")
    @Test
    fun aConnectCancelledInItsHandshakeLetsGo() =
        trusting(TlsVersion.Tls13) { _, trust ->
            val silent = PlatformTcpListener.allocate()
            val greeted = CompletableDeferred<TcpConnection>()
            val clients = silent.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val held = trust.contexts.of(TlsConfig.Default)
            coroutineScope {
                val server =
                    launch {
                        clients.collect {
                            it.readBuffer(10.seconds).freeIfNeeded() // the ClientHello
                            greeted.complete(it)
                        }
                    }
                val connect = async { trust.handshakeWith(silent.port().number) }
                val peer = greeted.await()
                connect.cancelAndJoin()
                peer.close()
                server.cancelAndJoin()
            }
            silent.close()
            trust.replaceCaFile(UNRELATED_ROOT_PEM)
            trust.contexts.of(TlsConfig.Default).release()
            held.release()
            assertFalse(held.hold(), "the cancelled connect holds it still")
        }

    private fun trusting(
        version: TlsVersion,
        block: suspend (SessionTlsServer, TestTrust) -> Unit,
    ) = runTestNoTimeSkipping(timeout = 60.seconds) {
        val server = startSessionTlsServer(version)
        val trust = TestTrust()
        try {
            block(server, trust)
        } finally {
            trust.close()
            server.close()
        }
    }
}
