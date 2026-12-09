@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.socket.tcp

import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.data.readBuffer
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ServerCertificateRejectedException
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.TlsVersion
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import platform.posix.getpid
import platform.posix.mkdir
import platform.posix.remove
import platform.posix.rename
import platform.posix.rmdir
import kotlin.random.Random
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
    @Suppress("DEPRECATION")
    @Test
    fun theNameIsCheckedWhenTheSessionsConnectionDidNotCheckIt() =
        trusting(TlsVersion.Tls13) { server, trust ->
            val anyName = TlsConfig(verifyHostname = false)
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
            val silent = ServerSocket.allocate()
            val greeted = CompletableDeferred<ClientSocket>()
            val clients = silent.bind(host = "127.0.0.1")
            val held = trust.contexts.of(TlsConfig.Default)
            coroutineScope {
                val server =
                    launch {
                        clients.collect {
                            it.readBuffer(10.seconds).freeIfNeeded() // the ClientHello
                            greeted.complete(it)
                        }
                    }
                val connect = async { trust.handshakeWith(silent.port()) }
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

    private class TestTrust {
        private val directory = "/tmp/tls-trust-${getpid()}-${Random.nextLong().toULong()}"
        private val file = "$directory/ca.pem"
        private val hashed = "$directory/certs"
        val contexts = LinuxTlsContexts(listOf(CaLocation(file, hashed)))

        init {
            check(mkdir(directory, 0x1C0u) == 0 && mkdir(hashed, 0x1C0u) == 0) { "cannot make $directory" }
            replaceCaFile(AlpnTestCertificate.CERT_PEM)
        }

        fun replaceCaFile(pem: String) {
            writeFile("$file.new", pem + "\n")
            check(rename("$file.new", file) == 0)
        }

        suspend fun handshakeWith(
            port: Int,
            host: String = "localhost",
            tls: TlsConfig = TlsConfig.Default,
        ): HandshakeSeen = LinuxClientSocket(anyNameIsLoopback(tls), contexts).handshakeAs(host, port)

        fun close() {
            remove(file)
            rmdir(hashed)
            rmdir(directory)
        }
    }
}
