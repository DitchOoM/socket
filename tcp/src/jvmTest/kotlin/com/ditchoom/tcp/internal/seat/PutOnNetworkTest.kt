@file:OptIn(InternalSocketApi::class, EngineApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dial
import com.ditchoom.sansio.EngineApi
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.DefaultIs
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.beside
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds

/** The kernel's own word: a socket put on an interface reaches what is there, and not what the default route would. */
class PutOnNetworkTest {
    private val interfaces = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp }

    private fun on(index: Int): NetworkBinding =
        (AroundVpn.Never.beside(DefaultIs.NoVpn) as BesideDefault.May).on(NetworkPin.Interface(index))

    private fun ServerSocket.reachedFrom(binding: NetworkBinding) =
        runBlocking {
            val config = TcpConfig.client(TransportConfig.Default.withConnectTimeout(WAIT))
            val client = SeatTcpClientConnection(config, binding)
            try {
                client.open(Dial(inetAddress.hostAddress, localPort))
            } finally {
                client.close()
            }
        }

    private fun posix() = assumeTrue("no call puts a socket on an interface here", !System.getProperty("os.name").startsWith("Windows"))

    /** Over IPv6: a virtual machine's host may take 127.0.0.1 over an interface of its own (WSL's mirrored network does). */
    @Test
    fun aSocketOnTheLoopbackInterfaceReachesThisHost() {
        posix()
        val here = InetAddress.getByName("::1")
        assumeTrue("this host has no IPv6 loopback address", NetworkInterface.getByInetAddress(here) != null)
        ServerSocket(0, 50, here).use { it.reachedFrom(on(interfaces.first { card -> card.isLoopback }.index)) }
    }

    /** Over IPv4: macOS lets a socket of any interface reach ::1, which is on no network. */
    @Test
    fun aSocketOnAnotherInterfaceDoesNotReachWhatTheRoutesWould() {
        posix()
        val other =
            interfaces.firstOrNull {
                !it.isLoopback &&
                    !it.isPointToPoint &&
                    !it.name.startsWith("loopback") &&
                    it.inetAddresses.hasMoreElements()
            }
        assumeTrue("this host has the loopback interface only", other != null)
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            assertFailsWith<TransportException> { server.reachedFrom(on(other!!.index)) }
        }
    }

    @Test
    fun anInterfaceThatIsNotHereIsARefusalAndNeverTheDefaultRoute() {
        posix()
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            val thrown = assertFailsWith<TransportException> { server.reachedFrom(on(NO_SUCH_INTERFACE)) }
            assertEquals(NetworkRefusal.NoneIsHere, assertIs<TransportFailure.Connect.NoAllowedNetwork>(thrown.failure).why)
        }
    }

    @Test
    fun aPinOfAnotherPlatformIsRefused() {
        val handle = (AroundVpn.Never.beside(DefaultIs.NoVpn) as BesideDefault.May).on(NetworkPin.Handle(1L))
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            val thrown = assertFailsWith<TransportException> { server.reachedFrom(handle) }
            assertEquals(NetworkRefusal.CannotChoose, assertIs<TransportFailure.Connect.NoAllowedNetwork>(thrown.failure).why)
        }
    }

    private companion object {
        val WAIT = 700.milliseconds
        const val NO_SUCH_INTERFACE = 1_000_000
    }
}
