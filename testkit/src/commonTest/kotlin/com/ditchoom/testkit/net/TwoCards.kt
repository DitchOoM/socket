@file:OptIn(InternalSocketApi::class)

package com.ditchoom.testkit.net

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.InterfaceHolding
import com.ditchoom.address.InterfaceKind
import com.ditchoom.address.InterfaceName
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.io.readEach
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.getOrElse
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.connect
import com.ditchoom.transport.ConnectionNetwork
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkEnd
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.network.withNetworks
import com.ditchoom.udp.UdpSocket
import com.ditchoom.udp.bindUdp
import com.ditchoom.udp.connectUdp
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertIsNot
import kotlin.time.Duration.Companion.seconds

/**
 * A host with two network cards, for real: each leads to another host, both of which hold [SERVER], and only the one behind `card1` serves
 * there. The default route goes over `card0`. So whoever connects is on `card1`, whatever the routes say. The connecting side runs in a user
 * namespace below the one that owns the network: it has no privilege over it, as an app has none.
 */
internal object TwoCards {
    private const val SERVER = "10.9.0.9"
    private const val PORT = 7000

    /** Called as `sh -c TOPOLOGY <command> <args...>`: the command runs once with TWO_CARDS=serves, once with TWO_CARDS=dials. */
    val TOPOLOGY =
        """
        set -e
        mount -t sysfs sysfs /sys
        dir=$(mktemp -d)
        mkfifo "${'$'}dir/hold"
        exec 9<>"${'$'}dir/hold" 8<"${'$'}dir/hold"
        unshare --net cat <&8 8<&- 9>&- & host0=${'$'}!
        unshare --net cat <&8 8<&- 9>&- & host1=${'$'}!
        here=$(readlink /proc/$$/ns/net)
        ip link set lo up
        for i in 0 1; do
          eval "host=\${'$'}host${'$'}i"
          until [ "$(readlink /proc/${'$'}host/ns/net)" != "${'$'}here" ]; do :; done
          ip link add card${'$'}i type veth peer name far${'$'}i
          ip link set far${'$'}i netns ${'$'}host
          ip addr add 10.${'$'}i.0.1/24 dev card${'$'}i
          ip link set card${'$'}i up
          nsenter -t ${'$'}host -n sh -c "ip link set lo up; ip addr add 10.${'$'}i.0.2/24 dev far${'$'}i; ip addr add $SERVER/32 dev lo; ip link set far${'$'}i up"
          ip route add default via 10.${'$'}i.0.2 dev card${'$'}i metric 1${'$'}i
        done
        TWO_CARDS=serves nsenter -t ${'$'}host1 -n "${'$'}0" "${'$'}@" 8<&- 9>&- & server=${'$'}!
        until grep -qi ":1B58 .* 0A " /proc/${'$'}host1/net/tcp /proc/${'$'}host1/net/tcp6; do kill -0 ${'$'}server; sleep 0.05; done
        ( until [ -e "${'$'}dir/pull" ]; do sleep 0.05; done; ip link del card1 ) 8<&- 9>&- & puller=${'$'}!
        status=0
        TWO_CARDS=dials TWO_CARDS_PULL="${'$'}dir/pull" unshare --user "${'$'}0" "${'$'}@" 8<&- 9>&- || status=${'$'}?
        : > "${'$'}dir/pull"
        kill ${'$'}server
        wait ${'$'}puller || true
        exec 9>&- 8<&-
        rm -r "${'$'}dir"
        exit ${'$'}status
        """.trimIndent()

    suspend fun serves() {
        val listener = TcpListener.bind(BindTo.anyAddress(LocalPort.At(Port(PORT)))).fold({ it }, { error("not bound: $it") })
        coroutineScope {
            launch { listener.serve { awaitCancellation() } }
            // On the address itself, so that its answers come from there.
            bindUdp<Unit>(BindTo.at(IpAddress(SERVER), Port(PORT))) {
                receiveEach { send(it.peer, hello()) }
            }.getOrElse { error("not bound: $it") }
        }
    }

    /** [kindsTold]: whether this host says what its cards are, so that a default network is known for no VPN. [pull] takes `card1` out. */
    suspend fun dials(
        kindsTold: Boolean,
        pull: () -> Unit,
    ) {
        val named = { name: String -> AllowedNetworks.only(InterfaceName(name)) }
        notServed(dial(TransportConfig.Default), "the default route leads to the host that does not serve")
        notServed(dial(may(named("card0"))), "card0 leads there too")
        assertEquals(NetworkRefusal.NoneIsHere, whyNot(dial(may(named("card7")))))
        assertEquals(NetworkRefusal.NoneIsHere, whyNot(dial(may(named("lo")))))
        if (kindsTold) {
            connected(may(named("card1"))).close()
            notServed(dial(may(AllowedNetworks.only(InterfaceKind.Wired))), "the first cable is the default one")
        } else {
            assertEquals(NetworkRefusal.BesideVpn, whyNot(dial(may(named("card1")))), "the default network may be a VPN")
        }
        connected(may(AllowedNetworks.only(InterfaceHolding(IpAddress("10.1.0.1")))).withAroundVpn(AroundVpn.Allowed)).close()

        datagrams(may(named("card1")).withAroundVpn(AroundVpn.Allowed), echoed = true)
        datagrams(may(named("card0")), echoed = false)
        assertIs<TransportFailure.Listen.NoAllowedNetwork>(
            assertIs<NotBound>(bindUdp<Unit>(config = may(named("card7"))) { }.fold({ error("bound") }, { it })).why,
        )

        val connection = connected(may(named("card1")).withAroundVpn(AroundVpn.Allowed))
        pull()
        val lost = assertIs<LossCause.Failed>(assertIs<End.Lost>(connection.readEach { }).cause).failure
        assertIs<TransportFailure.Closed.NetworkLost>(lost)
        assertEquals(NetworkEnd.Gone, lost.why)
        assertEquals<ConnectionNetwork>(ConnectionNetwork.Known(InterfaceName("card1")), lost.network)
        assertEquals(NetworkRefusal.NoneIsHere, whyNot(dial(may(named("card1")))))
        println("TWO-CARDS done")
    }

    /** A connected and an unconnected channel of [config] send to the server: whether both hear their datagram again. */
    private suspend fun datagrams(
        config: TransportConfig,
        echoed: Boolean,
    ) {
        val hello = hello()
        val heard = ArrayList<Boolean>()
        connectUdp(Dial(SERVER, PORT) as Dial.HostPort, config = config) {
            send(hello)
            heard += withTimeoutOrNull(WAIT) { receive { } is DatagramReceipt.Received } == true
        }.getOrElse { error("not connected: $it") }
        val server = UdpSocket.resolve(Host(SERVER), Port(PORT)).getOrElse { error("$it") }
        bindUdp(config = config) {
            send(server, hello)
            heard += withTimeoutOrNull(WAIT) { receive { } is DatagramReceipt.Received } == true
        }.getOrElse { error("not bound: $it") }
        assertEquals(listOf(echoed, echoed), heard, "$config")
    }

    private fun hello() =
        BufferFactory.deterministic().allocate(1.bytes).apply {
            writeByte(1)
            resetForRead()
        }

    private val WAIT = 2.seconds

    private fun may(allowed: AllowedNetworks) = TransportConfig.Default.withNetworks(allowed)

    private suspend fun dial(config: TransportConfig) = TcpConnection.connect(Dial(SERVER, PORT), config)

    private suspend fun connected(config: TransportConfig): TcpConnection = dial(config).fold({ it }, { error("not connected: $it") })

    private fun notServed(
        dialled: com.ditchoom.outcome.Outcome<TcpConnection>,
        because: String,
    ) {
        val failure = dialled.fold({ error("connected, though $because") }, { it })
        if (failure is Unreachable) assertIsNot<TransportFailure.Connect.NoAllowedNetwork>(failure.why, "$because, not $failure")
    }

    private fun whyNot(dialled: com.ditchoom.outcome.Outcome<TcpConnection>): NetworkRefusal {
        val failure: Failure = dialled.fold({ error("connected") }, { it })
        return assertIs<TransportFailure.Connect.NoAllowedNetwork>(assertIs<Unreachable>(failure).why).why
    }
}
