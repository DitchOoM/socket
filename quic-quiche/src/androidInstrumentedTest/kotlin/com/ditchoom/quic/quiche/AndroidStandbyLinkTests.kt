package com.ditchoom.quic.quiche

import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import android.telephony.TelephonyManager
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.core.edge.LinkedSocket
import com.ditchoom.quic.quiche.core.edge.OptionVerdict
import com.ditchoom.quic.quiche.core.edge.SocketRoutes
import com.ditchoom.quic.quiche.core.edge.io
import com.ditchoom.quic.quiche.core.edge.specOf
import com.ditchoom.quic.quiche.core.edge.verdictOn
import com.ditchoom.quic.quiche.core.loop.platformLinks
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.link.HeldLinks
import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.quic.quiche.link.LinkNotHeld
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.network.AllowedRoutes
import com.ditchoom.transport.network.StandbySource
import com.ditchoom.transport.network.standbySourceOfThisDevice
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.Opened
import org.junit.Assume.assumeTrue
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.DatagramChannel
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The standby link on a device, on either stack: the core holds Android's cellular standby, and a `qnet` socket is
 * pinned to the cellular network's handle (`android_setsocknetwork`) before it binds and connects. On an emulator the
 * cellular network is the radio's mock, attached beside Wi-Fi by `ConnectivityManager.requestNetwork`.
 */
@OptIn(InternalDatagramLoopApi::class)
class AndroidStandbyLinkTests {
    private val links by lazy { assertIs<NetStack.Native>(testNetStack, "Android runs qnet").platformLinks() }
    private val owned = ArrayList<NativeBytes>()
    private val closing = ArrayList<AutoCloseable>()

    @AfterTest
    fun freeAll() {
        closing.asReversed().forEach { it.close() }
        owned.forEach { it.free() }
    }

    @Test
    fun theStandbyLinkIsHeldOnEitherStack(): Unit =
        recordedBlocking {
            val options =
                QuicOptions.Default
                    .withApplicationProtocols(
                        listOf(ApplicationProtocol("test")),
                    ).withStandbyLink(StandbyLink.KeepReady)
            assertIs<StandbySource.Holdable>(standbySourceOfThisDevice)
            assertIs<OptionVerdict.Honoured>(verdictOn(options))
        }

    /** A second socket pinned to cellular opens, connects and sends, and leaves from the cellular network's address. */
    @Test
    fun aQnetSocketPinnedToTheCellularNetworkSendsAndLeavesFromIt(): Unit =
        recordedBlocking {
            val (network, link) = cellular()
            val cellularV4 = link.linkAddresses.map { it.address }.filterIsInstance<Inet4Address>()
            if (cellularV4.isEmpty()) {
                val why = "the cellular network ${link.interfaceName} has no IPv4 address: ${link.linkAddresses}"
                recordSkip(
                    AndroidStandbyLinkTests::class,
                    SkipReason.HostBehaviourDiffers(why),
                    SkipGate.HostCannotProvideIt("an IPv4 address on the cellular network"),
                )
                assumeTrue(why, false)
            }
            val pin =
                SocketPin.Network(
                    NetworkId.Link(NetworkKind.Cellular, network.networkHandle),
                    NetworkPin.Handle(network.networkHandle),
                )

            // Sends: a receiver on the device's own cellular address hears the pinned socket.
            val receiver = DatagramChannel.open().also { closing += it }
            receiver.bind(InetSocketAddress(cellularV4.first(), 0))
            val toReceiver = client(receiver.localAddress as InetSocketAddress)
            val second = SocketTicket.FIRST.next()
            val opened = assertIs<Beside.Opened>(toReceiver.open(second, ANY_V4, pin))
            val batch = SendBatch(native(DATAGRAM), BatchLimits(1, DATAGRAM))
            batch.storage.putInt(0, MARK)
            batch.commit(DATAGRAM, 0L, SendTarget.ConnectedPeer, second)
            assertIs<BatchSent.All>(toReceiver.send(batch))
            val into = ByteBuffer.allocate(DATAGRAM)
            receiver.socket().soTimeout = RECEIVE_MILLIS
            val from = receiver.socket().let { s -> java.net.DatagramPacket(into.array(), DATAGRAM).also { s.receive(it) } }
            assertEquals(opened.local.port, from.port, "the datagram came from another socket")
            assertEquals(MARK, into.order(ByteOrder.nativeOrder()).getInt(0))

            // Leaves from cellular: toward an address off the device, the pinned socket's route is cellular's, whatever
            // the default network is.
            val offDevice = client(InetSocketAddress(InetAddress.getByName(TEST_NET_V4), DISCARD_PORT))
            val pinned = assertIs<Beside.Opened>(offDevice.open(second, ANY_V4, pin)).local
            val pinnedAddress = InetAddress.getByAddress(v4Bytes(pinned.lo))
            assertTrue(pinnedAddress in cellularV4, "the pinned socket left from $pinnedAddress, not cellular's $cellularV4")
            val connectivity = connectivity()
            if (connectivity.activeNetwork != network) {
                val unpinned = assertIs<Beside.Opened>(offDevice.open(second.next(), ANY_V4, SocketPin.Default)).local
                assertNotEquals(pinned.lo, unpinned.lo, "the default route leaves from cellular too: the pin proves nothing here")
            }
        }

    /**
     * A move onto the pinned network on a family the connection's peer is not of (an IPv4 socket for an IPv6 peer, whose
     * connect the kernel refuses with EAFNOSUPPORT) is refused at once as a typed refusal, not a wait, and leaves no
     * descriptor: the connection stays on its socket.
     */
    @Test
    fun aPinnedSocketOfTheOtherFamilyThanThePeerIsRefusedTypedAtOnce(): Unit =
        recordedBlocking {
            val (network, _) = cellular()
            val pin =
                SocketPin.Network(
                    NetworkId.Link(NetworkKind.Cellular, network.networkHandle),
                    NetworkPin.Handle(network.networkHandle),
                )
            val toV6 = client(PeerKey.v6(DISCARD_PORT, TEST_NET_V6_HI, 1L), ANY_V6)
            val refused = assertIs<Beside.Refused>(toV6.open(SocketTicket.FIRST.next(), ANY_V4, pin))
            assertEquals(DatagramRefusal.Address.FamilyUnsupported, assertIs<LinkSocketRefused>(refused.thrown.throwable).refusal)
            assertFailsWith<LinkNotHeld>("a socket was left for a refused move") { toV6.waitsOf(SocketTicket.FIRST.next()) }
        }

    /** A handle the platform will not pin to (no such network) is refused typed, and no socket is opened for it. */
    @Test
    fun aHandleThePlatformRefusesToPinIsAPinRefusal(): Unit =
        recordedBlocking {
            val toReceiver = client(InetSocketAddress(InetAddress.getByName(TEST_NET_V4), DISCARD_PORT))
            val pin =
                SocketPin.Network(
                    NetworkId.Link(NetworkKind.Cellular, UNKNOWN_HANDLE),
                    NetworkPin.Handle(UNKNOWN_HANDLE),
                )
            val refused = assertIs<Beside.Refused>(toReceiver.open(SocketTicket.FIRST.next(), ANY_V4, pin))
            assertIs<DatagramRefusal.Pin>(assertIs<LinkSocketRefused>(refused.thrown.throwable).refusal)
            assertFailsWith<LinkNotHeld>("a socket was left for a refused pin") { toReceiver.waitsOf(SocketTicket.FIRST.next()) }
        }

    /**
     * The cellular network the radio attaches, held for the test: the platform's answer to a request for one, within
     * [ATTACH_SECONDS]. An image without telephony, or a phone with no SIM ready, is a counted skip. When none attaches, the failure lists every network
     * the platform reported while waiting, with its transports, interface and when.
     */
    private fun cellular(): Pair<Network, LinkProperties> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) {
            val why = "this device has no telephony (${PackageManager.FEATURE_TELEPHONY}), so no cellular network to pin to"
            recordSkip(
                AndroidStandbyLinkTests::class,
                SkipReason.TransportUnavailable(why),
                SkipGate.HostCannotProvideIt("a cellular radio"),
            )
            assumeTrue(why, false)
        }
        // A phone is not an emulator: its cellular network is the SIM's, and with no SIM in it, or none ready, no network
        // will ever attach, so waiting for one only fails the test for the device's lack. An emulator's radio is a mock that
        // always attaches one, so there a network that does not attach stays a failure.
        val simState = context.getSystemService(TelephonyManager::class.java)?.simState ?: TelephonyManager.SIM_STATE_UNKNOWN
        if (!isEmulator() && simState != TelephonyManager.SIM_STATE_READY) {
            val why = "this device has telephony but no SIM ready (state $simState), so no cellular network will attach to pin to"
            recordSkip(
                AndroidStandbyLinkTests::class,
                SkipReason.TransportUnavailable(why),
                SkipGate.HostCannotProvideIt("a cellular network (a SIM in a phone)"),
            )
            assumeTrue(why, false)
        }
        val connectivity = connectivity()
        val requestedAt = Instant.now()
        val since = SystemClock.elapsedRealtime()
        val seen = ConcurrentLinkedQueue<String>()
        val watcher =
            object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities,
                ) {
                    seen += "+${SystemClock.elapsedRealtime() - since} ms network $network ${transportsOf(networkCapabilities)}"
                }

                override fun onLinkPropertiesChanged(
                    network: Network,
                    linkProperties: LinkProperties,
                ) {
                    seen += "+${SystemClock.elapsedRealtime() - since} ms network $network on ${linkProperties.interfaceName}"
                }

                override fun onLost(network: Network) {
                    seen += "+${SystemClock.elapsedRealtime() - since} ms network $network lost"
                }
            }
        connectivity.registerNetworkCallback(NetworkRequest.Builder().build(), watcher)
        closing += AutoCloseable { connectivity.unregisterNetworkCallback(watcher) }
        val attached = LinkedBlockingQueue<Network>()
        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    attached.offer(network)
                }
            }
        val request =
            NetworkRequest
                .Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
        connectivity.requestNetwork(request, callback)
        closing += AutoCloseable { connectivity.unregisterNetworkCallback(callback) }
        val network =
            attached.poll(ATTACH_SECONDS, TimeUnit.SECONDS) ?: throw AssertionError(
                "no cellular network attached within ${ATTACH_SECONDS}s of the request at $requestedAt, on a device with " +
                    "telephony. The platform reported: ${seen.ifEmpty { listOf("no network at all") }.joinToString("; ")}",
            )
        val link = connectivity.getLinkProperties(network) ?: throw AssertionError("the cellular network $network has no link properties")
        return network to link
    }

    private fun isEmulator(): Boolean =
        Build.HARDWARE.let { it.contains("ranchu") || it.contains("goldfish") } || Build.FINGERPRINT.startsWith("generic")

    private fun transportsOf(capabilities: NetworkCapabilities): List<String> =
        TRANSPORTS
            .filter {
                capabilities.hasTransport(it.first)
            }.map { it.second }

    private fun connectivity(): ConnectivityManager =
        InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(ConnectivityManager::class.java)

    /** A `qnet` client socket on the default route, connected to the IPv4 [peer]. */
    private fun client(peer: InetSocketAddress): HeldLinks = client(PeerKey.v4(peer.port, v4Long(peer.address as Inet4Address)), ANY_V4)

    /** A `qnet` client socket on the default route, bound to [bind]'s family and connected to [peer]. */
    private fun client(
        peer: PeerKey,
        bind: PeerKey,
    ): HeldLinks {
        val path = SocketPeer.Connected(peer)
        val spec = specOf(bind, path, SocketBuffers.Default, links.clients, NetworkBinding.DefaultRoute, UdpBatching.OneDatagramPerCall)
        val opened = assertIs<Opened.Link>(links.engine.open(spec))
        return LinkedSocket(
            opened,
            links,
            path,
            SocketBuffers.Default,
            UdpBatching.OneDatagramPerCall,
            links.clients,
            NetworkBinding.DefaultRoute,
            routes,
        ).io(LinkLedger()) {}
            .also { io -> closing += AutoCloseable { io.close() } }
    }

    /** The device may be on a VPN of its owner's: the test is about the pin, and not about that. */
    private val routes =
        SocketRoutes.Of(
            AllowedRoutes(
                AllowedNetworks.All,
                AroundVpn.Allowed,
                Dialed.Target(Dial(TEST_NET_V4, DISCARD_PORT)),
                NetworkMonitor.AlwaysAvailable,
            ),
        )

    private fun native(size: Int): NativeBytes =
        assertIs<Addressed.Native>(NativeBytes.of(BufferPool.io.allocate(size.bytes))).bytes.also { owned.add(it) }

    private fun v4Long(address: Inet4Address): Long = ByteBuffer.wrap(address.address).int.toLong() and 0xFFFF_FFFFL

    private fun v4Bytes(lo: Long): ByteArray = ByteBuffer.allocate(4).putInt(lo.toInt()).array()

    private companion object {
        val ANY_V4 = PeerKey.v4(0, 0L)
        val ANY_V6 = PeerKey.v6(0, 0L, 0L)
        const val DATAGRAM = 64
        const val MARK = 0x5EED
        const val RECEIVE_MILLIS = 5_000
        const val ATTACH_SECONDS = 30L
        val TRANSPORTS =
            listOf(
                NetworkCapabilities.TRANSPORT_CELLULAR to "CELLULAR",
                NetworkCapabilities.TRANSPORT_WIFI to "WIFI",
                NetworkCapabilities.TRANSPORT_ETHERNET to "ETHERNET",
                NetworkCapabilities.TRANSPORT_BLUETOOTH to "BLUETOOTH",
                NetworkCapabilities.TRANSPORT_VPN to "VPN",
            )
        const val ONCE_MILLIS = 2_000L

        /** RFC 5737 / RFC 3849 documentation addresses: routed by a default route, answered by nobody. */
        const val TEST_NET_V4 = "192.0.2.1"
        const val TEST_NET_V6_HI = 0x2001_0DB8_0000_0000L
        const val DISCARD_PORT = 9

        /** A handle no network has: netId 0xFFFF in Android's handle encoding. */
        const val UNKNOWN_HANDLE = 0x0000_FFFF_0FAC_ADEL
    }
}
