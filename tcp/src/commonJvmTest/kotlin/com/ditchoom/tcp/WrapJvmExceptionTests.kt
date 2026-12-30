package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.writeText
import com.ditchoom.io.JdkErrnoTable
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.LossKind
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.HostResolver
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readBuffer
import com.ditchoom.transport.readString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.net.ConnectException
import java.net.UnknownHostException
import java.nio.channels.AsynchronousCloseException
import java.nio.channels.ClosedChannelException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * Unit tests for [wrapJvmException] — the centralized JVM → SocketException mapping.
 *
 * Tests every branch with synthetic JVM exceptions, no network I/O needed.
 */
class WrapJvmExceptionTests {
    /** The English-phrase arms, as a host without a translated libc (or a lookup table) reads them. */
    private fun english(
        ex: Throwable,
        context: WhileDialing = WhileDialing.Not(SocketOperation.Read),
    ) = wrapJvmException(ex, context, JvmHost.Other, JdkErrnoTable.NotLocalized)

    // ==================== ConnectException branches ====================

    @Test
    fun connectException_refused_mapsToSocketConnectionRefusedException() {
        val original = ConnectException("Connection refused")
        val result = english(original, WhileDialing.To(Dialed.Target(Dial("localhost", 8080))))
        val refused = assertIs<TransportFailure.Connect.Refused>(result.failure)
        assertEquals("localhost", refused.dialedHost())
        assertEquals(8080, refused.dialedPort())
        assertSame(original, result.cause)
        assertNotNull(refused.platform)
    }

    @Test
    fun connectException_timedOut_mapsToSocketTimeoutException() {
        val original = ConnectException("Connection timed out")
        val result = english(original, WhileDialing.To(Dialed.Target(Dial("10.0.0.1", 443))))
        val timeout = assertIs<TransportFailure.Connect.OsTimedOut>(result.failure)
        assertTrue(timeout.description.contains("10.0.0.1:443"), timeout.description)
        assertSame(original, result.cause)
    }

    @Test
    fun connectException_networkUnreachable_mapsToNetworkUnreachable() {
        val original = ConnectException("Network is unreachable")
        val result = english(original, WhileDialing.To(Dialed.Target(Dial("example.com", 80))))
        assertIs<TransportFailure.Connect.NetworkUnreachable>(assertIs<TransportException>(result).failure)
        assertSame(original, result.cause)
    }

    @Test
    fun connectException_noRouteToHost_mapsToHostUnreachable() {
        val original = ConnectException("No route to host")
        val result = english(original, WhileDialing.To(Dialed.Target(Dial("example.com", 80))))
        assertIs<TransportFailure.Connect.HostUnreachable>(assertIs<TransportException>(result).failure)
        assertSame(original, result.cause)
    }

    @Test
    fun connectException_generic_mapsToSocketIOException() {
        val original = ConnectException("Some other connect error")
        val result = english(original)
        assertIs<TransportFailure.Io>(assertIs<TransportException>(result).failure)
        assertSame(original, result.cause)
    }

    // The JDK types only EHOSTUNREACH and ECONNREFUSED/ETIMEDOUT; ENETUNREACH is a plain SocketException (found on alien's WSL2).
    @Test
    fun plainSocketException_networkUnreachable_mapsToNetworkUnreachable() {
        val original = java.net.SocketException("Network is unreachable (connect failed)")
        val result = english(original, WhileDialing.To(Dialed.Target(Dial("example.com", 80))))
        assertIs<TransportFailure.Connect.NetworkUnreachable>(assertIs<TransportException>(result).failure)
        assertSame(original, result.cause)
    }

    @Test
    fun noRouteToHostException_mapsToHostUnreachable() {
        val original = java.net.NoRouteToHostException("No route to host (Host unreachable)")
        val result = english(original, WhileDialing.To(Dialed.Target(Dial("example.com", 80))))
        assertIs<TransportFailure.Connect.HostUnreachable>(assertIs<TransportException>(result).failure)
        assertSame(original, result.cause)
    }

    // ==================== UnknownHostException ====================

    @Test
    fun unknownHostException_mapsToSocketUnknownHostException() {
        val original = UnknownHostException("bad.host")
        val result = english(original, WhileDialing.To(Dialed.Target(Dial("bad.host", 80))))
        val unknown = assertIs<TransportFailure.UnknownHost.ResolveFailed>(result.failure)
        assertEquals(ResolveFailure.Unexplained, unknown.why, "the JDK has one exception for every failure of a lookup")
        assertEquals("bad.host", unknown.name.ascii)
        assertSame(original, result.cause)
    }

    // ==================== Channel close exceptions ====================

    @Test
    fun asynchronousCloseException_mapsToSocketClosedGeneral() {
        val original = AsynchronousCloseException()
        val result = english(original)
        assertIs<ClosedFault>(assertIs<TransportException>(result).failure)
        assertSame(original, result.cause)
    }

    @Test
    fun closedChannelException_mapsToSocketClosedGeneral() {
        val original = ClosedChannelException()
        val result = english(original)
        assertIs<ClosedFault>(assertIs<TransportException>(result).failure)
        assertSame(original, result.cause)
    }

    // ==================== SSL exceptions ====================

    @Test
    fun sslHandshakeException_mapsToSSLHandshakeFailedException() {
        val original = javax.net.ssl.SSLHandshakeException("certificate expired")
        val result = english(original)
        assertIs<TransportFailure.Tls>(assertIs<TransportException>(result).failure)
        assertTrue(result.message.contains("certificate expired"))
        assertSame(original, result.cause)
    }

    @Test
    fun sslException_mapsToSSLProtocolException() {
        val original = javax.net.ssl.SSLException("protocol error")
        val result = english(original)
        assertIs<TlsFault>(assertIs<TransportException>(result).failure)
        assertTrue(result.message.contains("protocol error"))
        assertSame(original, result.cause)
    }

    // ==================== IOException branches ====================

    @Test
    fun ioException_brokenPipe_mapsToSocketClosedBrokenPipe() {
        val original = java.io.IOException("Broken pipe")
        val result = english(original)
        assertIs<TransportFailure.Closed.BrokenPipe>(assertIs<TransportException>(result).failure)
        assertSame(original, result.cause)
    }

    @Test
    fun ioException_connectionReset_mapsToSocketClosedConnectionReset() {
        val original = java.io.IOException("Connection reset")
        val result = english(original)
        assertIs<TransportFailure.Closed.ConnectionReset>(assertIs<TransportException>(result).failure)
        assertSame(original, result.cause)
    }

    // The rows below feed the JDK's exception for the row's errno to the mapper (pinned): the conditions need a dead peer, a netd or
    // root (a prohibit or blackhole route), which a loopback test cannot make. The JDK's class and strerror text are from OpenJDK Net.c:130-167.

    @Test
    fun l10_etimedoutOnReadOrWrite_isPeerUnanswered() {
        val result = english(java.io.IOException("Connection timed out"))
        assertEquals(LossKind.PeerUnanswered, assertIs<TransportFailure.Closed.LinkLost>(result.failure).why)
    }

    @Test
    fun l8_theKeptIcmpErrnosOnReadOrWrite_arePeerUnanswered() {
        listOf("No route to host", "Network is unreachable", "Host is down").forEach { text ->
            val result = english(java.io.IOException(text))
            assertEquals(LossKind.PeerUnanswered, assertIs<TransportFailure.Closed.LinkLost>(result.failure).why, text)
        }
    }

    @Test
    fun l26_econnabortedOnReadOrWrite_isDestroyedByOs() {
        val result = english(java.io.IOException("Software caused connection abort"))
        assertEquals(LossKind.DestroyedByOs, assertIs<TransportFailure.Closed.LinkLost>(result.failure).why)
    }

    @Test
    fun l26b_econnabortedAtConnect_isTheOsDestroyingTheSocketWhileConnecting() {
        val original = java.net.SocketException("Software caused connection abort (connect failed)")
        val result = english(original, WhileDialing.To(Dialed.Target(Dial("example.com", 80))))
        assertEquals(LossKind.DestroyedByOs, assertIs<TransportFailure.Connect.LinkLost>(result.failure).why)
        assertSame(original, result.cause)
    }

    @Test
    fun l18_eaccesAtConnect_arrivesAsABindException_andIsTheSystemsPolicy() {
        val original = java.net.BindException("Permission denied (connect failed)")
        val result = english(original, WhileDialing.To(Dialed.Target(Dial("example.com", 80))))
        assertEquals(NetworkAccess.SystemPolicy, assertIs<TransportFailure.Connect.AccessDenied>(result.failure).access)
        assertSame(original, result.cause)
    }

    @Test
    fun l18_epermAtConnect_isTheSystemsPolicy() {
        val result =
            english(java.net.SocketException("Operation not permitted"), WhileDialing.To(Dialed.Target(Dial("example.com", 80))))
        assertEquals(NetworkAccess.SystemPolicy, assertIs<TransportFailure.Connect.AccessDenied>(result.failure).access)
    }

    @Test
    fun l23b_einvalAtConnect_isARoutePolicy() {
        val result = english(java.net.SocketException("Invalid argument"), WhileDialing.To(Dialed.Target(Dial("example.com", 80))))
        assertEquals(NetworkAccess.RoutePolicy, assertIs<TransportFailure.Connect.AccessDenied>(result.failure).access)
    }

    /** macOS's word for a connect of a socket to itself, at every address of this host's own loopback; elsewhere, and on Linux, EINVAL keeps its meaning. */
    @Test
    fun einvalOfAMacsConnectToItself_isARefusal() {
        fun answered(
            to: Dialed,
            host: JvmHost,
        ) = wrapJvmException(java.net.SocketException("Invalid argument"), WhileDialing.To(to), host, JdkErrnoTable.NotLocalized).failure

        for (address in listOf("127.0.0.1", "127.0.0.2", "::1", "::ffff:127.0.0.1", "localhost")) {
            val dial = Dial(address, 50_000)
            assertIs<TransportFailure.Connect.Refused>(answered(Dialed.Target(dial), JvmHost.Mac), address)
            assertIs<TransportFailure.Connect.AccessDenied>(answered(Dialed.Target(dial), JvmHost.Other), address)
        }
        val itself = Dialed.Endpoint(SocketAddress(IpAddress("127.0.0.1"), Port(50_000)), Dial("example.com", 50_000))
        assertIs<TransportFailure.Connect.Refused>(answered(itself, JvmHost.Mac))
        assertIs<TransportFailure.Connect.AccessDenied>(answered(Dialed.Target(Dial("192.0.2.1", 80)), JvmHost.Mac))
    }

    @Test
    fun theSamePhrasesOutsideAConnect_areNotAccessDenied() {
        assertIs<TransportFailure.Io>(english(java.net.SocketException("Invalid argument")).failure)
    }

    @Test
    fun ioException_closedWordsWithoutAType_areNotACloseButKeepTheMessage() {
        // J15: no Unix JDK path writes "closed" for a local close, and the Windows text is the system's language: the type names a close.
        val original = java.io.IOException("Stream closed")
        val result = english(original)
        assertIs<com.ditchoom.transport.IoFault.Unmapped>(assertIs<TransportException>(result).failure)
        assertSame(original, result.cause)
    }

    @Test
    fun ioException_generic_mapsToSocketIOException() {
        val original = java.io.IOException("Disk error or something")
        val result = english(original)
        assertIs<TransportFailure.Io>(assertIs<TransportException>(result).failure)
        assertSame(original, result.cause)
    }

    // ==================== SocketTimeoutException (java.net) ====================

    @Test
    fun javaSocketTimeoutException_isUnmapped_becauseOnlyAdaptorsThrowIt() {
        // J14: the arm is deleted. Only the java.net adaptors throw it (never a SocketChannel), so there is no row to read a timeout from.
        val original = java.net.SocketTimeoutException("Read timed out")
        val result = english(original)
        val unmapped = assertIs<IoFault.Unmapped>(assertIs<TransportException>(result).failure)
        assertEquals(PlatformCode.Jdk("java.net.SocketTimeoutException"), unmapped.code)
        assertSame(original, result.cause)
    }

    // ==================== Passthrough ====================

    @Test
    fun socketException_passesThrough() {
        val original =
            TransportException(IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(5), PlatformDetail.Text("already wrapped")))
        val result = english(original)
        assertSame(original, result, "Already-wrapped SocketException should pass through")
    }

    @Test
    fun socketClosedException_passesThrough() {
        val original = TransportException(ClosedFault.Closed)
        val result = english(original)
        assertSame(original, result)
    }

    // ==================== Fallback ====================

    @Test
    fun runtimeException_mapsToSocketIOException() {
        val original = RuntimeException("unexpected")
        val result = english(original)
        assertIs<TransportFailure.Io>(assertIs<TransportException>(result).failure)
        assertSame(original, result.cause)
    }

    // ==================== DNS resolution (JvmHostResolver) ====================

    @Test
    fun jvmResolver_unknownHost_isAFailedAnswerThatDoesNotSayWhy() =
        runTestNoTimeSkipping {
            val answer = HostResolver.platform().resolve(Host.Localhost.let { Host("this.host.does.not.exist.invalid") as Host.Name })
            val failed = assertIs<Resolution.Failed>(answer)
            assertEquals("this.host.does.not.exist.invalid", failed.name.ascii)
            assertEquals(ResolveFailure.Unexplained, failed.why)
        }

    // ==================== Integration: read from closed peer ====================

    @Test
    fun readFromClosedSocket_producesSocketClosedException() =
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val serverFlow = server.bindLoopback()
            val clientConnected = Mutex(locked = true)

            val serverJob =
                launch(Dispatchers.Default) {
                    serverFlow.serveEach { client ->
                        clientConnected.unlock()
                        client.write { writeText("hello") }.orThrow()
                    }
                }

            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial("127.0.0.1", server.port()))
            clientConnected.lockWithTimeout()

            val data = client.readString(deadline = 1.seconds)
            assertEquals("hello", data)

            try {
                client.readBuffer(1.seconds)
                fail("Should have thrown")
            } catch (e: TransportException) {
                if (e.failure !is TransportFailure.Closed) throw e
                // Expected
            }

            client.close()
            server.close()
            serverJob.cancel()
        }
}

private fun TransportFailure.Connect.dialedHost(): String = dialed.dial.identity.toString()

private fun TransportFailure.Connect.dialedPort(): Int = dialed.dial.primaryPort.number
