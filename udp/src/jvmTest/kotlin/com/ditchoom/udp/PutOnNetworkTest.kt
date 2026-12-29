@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(
    InternalSocketApi::class,
    EngineApi::class,
    InternalDatagramLoopApi::class,
    ExperimentalDatagramApi::class,
    InternalIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.receive
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.EngineApi
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.DefaultIs
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.beside
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import java.net.InetAddress
import java.net.NetworkInterface
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds

/** The kernel's own word: a datagram socket put on an interface reaches what is there, and not what the default route would. */
class PutOnNetworkTest {
    private val interfaces = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp }

    private fun on(index: Int): NetworkBinding =
        (AroundVpn.Never.beside(DefaultIs.NoVpn) as BesideDefault.May).on(NetworkPin.Interface(index))

    private fun posix() = assumeTrue("no call puts a socket on an interface here", !System.getProperty("os.name").startsWith("Windows"))

    private suspend fun Datagrams.hears(): Boolean = withTimeoutOrNull(WAIT) { receive { } is DatagramReceipt.Received } == true

    private fun hello() =
        BufferFactory.deterministic().allocate(1.bytes).apply {
            writeByte(1)
            resetForRead()
        }

    /** Whether a connected channel on [binding] reaches this host's loopback address. */
    private fun connectedReachesThisHost(
        binding: NetworkBinding,
        family: IpFamily,
    ): Boolean =
        runBlocking {
            val server = UdpSocket.bind(BindTo.loopback(LocalPort.Ephemeral, family))
            try {
                val port = server.localAddress.port.number
                val channel =
                    UdpSocket.connect(
                        Dial(
                            if (family ==
                                IpFamily.V6
                            ) {
                                "::1"
                            } else {
                                "127.0.0.1"
                            },
                            port,
                        ) as Dial.HostPort,
                        binding = binding,
                    )
                try {
                    val _ = channel.send(hello())
                    server.hears()
                } finally {
                    channel.close()
                }
            } catch (_: UdpConnectException) {
                false
            } catch (_: DatagramSendException) {
                false
            } finally {
                server.close()
            }
        }

    /** Over IPv6: a virtual machine's host may take 127.0.0.1 over an interface of its own (WSL's mirrored network does). */
    @Test
    fun aConnectedChannelOnTheLoopbackInterfaceReachesThisHost() {
        posix()
        assumeTrue("this host has no IPv6 loopback address", NetworkInterface.getByInetAddress(InetAddress.getByName("::1")) != null)
        assertEquals(true, connectedReachesThisHost(on(interfaces.first { it.isLoopback }.index), IpFamily.V6))
    }

    /** Over IPv4: macOS lets a socket of any interface reach ::1, which is on no network. */
    @Test
    fun aConnectedChannelOnAnotherInterfaceDoesNotReachWhatTheRoutesWould() {
        posix()
        val other =
            interfaces.firstOrNull {
                !it.isLoopback &&
                    !it.isPointToPoint &&
                    !it.name.startsWith("loopback") &&
                    it.inetAddresses.hasMoreElements()
            }
        assumeTrue("this host has the loopback interface only", other != null)
        assertEquals(false, connectedReachesThisHost(on(other!!.index), IpFamily.V4))
    }

    /**
     * macOS: no other host is on the loopback interface, so the send is refused, whatever the default route is. (Its kernel lets an unconnected
     * socket of any interface reach 127.0.0.1, which is on no network. Linux is proved with two cards, in `TwoCardsNetnsTest`.)
     */
    @Test
    fun anUnconnectedChannelOnTheLoopbackInterfaceReachesNoOtherHost() {
        assumeTrue("macOS only", System.getProperty("os.name").startsWith("Mac"))
        runBlocking {
            val channel = UdpSocket.bind(binding = on(interfaces.first { it.isLoopback }.index))
            try {
                val elsewhere = UdpSocket.resolve(Host("192.0.2.1"), Port(9)).getOrElse { error("$it") }
                assertEquals<DatagramSend>(DatagramSend.Dropped.PathGone, channel.send(elsewhere, hello()))
            } finally {
                channel.close()
            }
        }
    }

    @Test
    fun anInterfaceThatIsNotHereIsARefusalAndNeverTheDefaultRoute() {
        posix()
        runBlocking {
            val connect =
                assertFailsWith<TransportException> { UdpSocket.connect(Dial("127.0.0.1", 9) as Dial.HostPort, binding = on(NOT_HERE)) }
            val bind = assertFailsWith<TransportException> { UdpSocket.bind(binding = on(NOT_HERE)) }
            for (thrown in listOf(connect, bind)) {
                assertEquals(NetworkRefusal.NoneIsHere, assertIs<TransportFailure.Connect.NoAllowedNetwork>(thrown.failure).why)
            }
        }
    }

    /** The engine of datagram links, and so of QUIC. */
    @Test
    fun theLinksEngineRefusesAnInterfaceThatIsNotHere() {
        posix()
        val engine = assertIs<QnetEngineLoad.Ready>(QnetDatagramEngine.ofThisHost()).engine
        val opened = engine.open(LinkSpec.of(LinkBind.Wildcard.of(WildcardStack.V4), on(NOT_HERE)))
        assertSame(DatagramRefusal.Pin.NetworkGone, assertIs<Opened.Refused>(opened).refusal)
    }

    private companion object {
        val WAIT = 500.milliseconds
        const val NOT_HERE = 1_000_000
    }
}
