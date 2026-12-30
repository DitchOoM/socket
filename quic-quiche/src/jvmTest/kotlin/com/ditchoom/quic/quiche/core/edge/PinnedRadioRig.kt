package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.Host
import com.ditchoom.address.InterfaceKind
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.conn.AccessGuard
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.loop.platformLinks
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.quic.quiche.sim.SimNetworkMonitor
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.Opened
import com.ditchoom.udp.Opening
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A radio source standing in for Android's: it records what it was asked, hands out a network-handle pin (as the platform's
 * `Network` does), answers through [answer], reports the radio's [states], and counts its releases.
 */
internal class FakeRadios(
    private val answer: suspend (NetworkKind.Radio, SocketPin.Network, FakeRadios) -> RadioAnswer = { _, pin, radios ->
        RadioAnswer.Attached(pin, radios.states)
    },
) {
    val asked = CopyOnWriteArrayList<NetworkKind.Radio>()

    /** Which network the radio has. */
    val states = MutableStateFlow<RadioNow>(RadioNow.Attached(rigPin(NetworkKind.Wifi)))
    private val releaseCount = AtomicInteger()
    private val released = Channel<Unit>(Channel.UNLIMITED)

    val releases: Int get() = releaseCount.get()

    /** Waits, bounded, until the request was let go once more. */
    suspend fun awaitRelease() = withTimeout(RIG_WAIT) { released.receive() }

    val source =
        RadioSource.Pinnable(setOf(NetworkKind.Wifi, NetworkKind.Cellular)) { radio ->
            asked += radio
            val pin = rigPin(radio)
            RadioRequest(
                answer = { answer(radio, pin, this) },
                release = {
                    releaseCount.incrementAndGet()
                    released.trySend(Unit)
                },
            )
        }
}

private fun rigPin(radio: NetworkKind.Radio) = SocketPin.Network(NetworkId.Link(radio, RIG_HANDLE), NetworkPin.Handle(RIG_HANDLE))

/** Only [radio], which no default network of the rig's is. */
internal fun only(radio: NetworkKind.Radio): AllowedNetworks =
    AllowedNetworks.only(if (radio == NetworkKind.Wifi) InterfaceKind.Wifi else InterfaceKind.Cellular)

/** What a connect that throws [failure] says of its networks. */
internal fun refusalOf(failure: TransportException): NetworkRefusal =
    assertIs<TransportFailure.Connect.NoAllowedNetwork>(failure.failure).why

/** A core connect to [port] with [radios] for its radio source that may use [networks], on [loops], beside the default network [network] names, a cable. */
internal suspend fun pinnedConnect(
    port: Int,
    options: QuicClientOptions,
    radios: RadioSource,
    loops: LoopSet,
    networks: AllowedNetworks,
    network: suspend () -> NetworkMonitor = { SimNetworkMonitor.on(NetworkId.Link(NetworkKind.Ethernet, 1L)) },
    wrapIo: (EndpointLinks) -> EndpointLinks = { it },
): CoreClient =
    onIo {
        coreConnect(
            loops = loops,
            mismatch = MismatchResponse.Fail,
            host = Host(RIG_LOOPBACK),
            port = port,
            identity = Host("localhost"),
            options = options,
            factory = BufferFactory.Default,
            api = loadQuicheApi(),
            deadline = ConnectDeadline.after(RIG_WAIT, realClock.clocks),
            readPolicy = Deadline.Within(RIG_WAIT),
            writePolicy = Deadline.Within(RIG_WAIT),
            flight = TEST_FLIGHT,
            access = AccessGuard.Unguarded,
            radios = radios,
            networks = networks,
            // The rig's server is on loopback, which stands for a peer over a network.
            reach = { PeerReach.OverANetwork },
            wrapIo = wrapIo,
            network = network,
        )
    }

/**
 * The links a pinned-radio test opens its sockets with: the stack's own, except that a network-handle pin, which a desktop's engine cannot
 * honour, is recorded in [bindings] and opened on the default route (where Android's engine pins it), or refused as [refusal] when one is given.
 */
internal class RigLinks(
    private val refusal: DatagramRefusal.OpenRefusal? = null,
) {
    /** The binding each socket asked for, in order. */
    val bindings = CopyOnWriteArrayList<NetworkBinding>()

    fun links(stack: NetStack): NativeLinks {
        val real = stack.platformLinks()
        return NativeLinks(
            object : DatagramEngine {
                override fun openWithoutWaiting(spec: LinkSpec): Opening = Opening.Settled(open(spec))

                override fun open(spec: LinkSpec): Opened {
                    bindings += spec.binding
                    if (spec.binding == NetworkBinding.DefaultRoute) return real.engine.open(spec)
                    if (refusal != null) return Opened.Refused(refusal)
                    return real.engine.open(
                        LinkSpec
                            .of(spec.bind, NetworkBinding.DefaultRoute)
                            .withPeering(spec.peering)
                            .withBuffers(spec.buffers)
                            .withBatching(spec.batching)
                            .withFragmentation(spec.fragmentation)
                            .withWatch(spec.watch)
                            .withAt(spec.at),
                    )
                }
            },
            real.probe,
            real.watch,
            real.clients,
        )
    }
}

internal const val RIG_HANDLE = 7L
internal const val RIG_LOOPBACK = "127.0.0.1"
internal val RIG_WAIT = 10.seconds
