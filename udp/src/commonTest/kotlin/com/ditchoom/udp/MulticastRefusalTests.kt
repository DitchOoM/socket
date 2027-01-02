@file:OptIn(ExperimentalDatagramApi::class, InternalSocketApi::class)

package com.ditchoom.udp

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.close
import com.ditchoom.udp.MulticastInterface.ByName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** What a multicast channel refuses is an answer of one shape on every platform, on real sockets. */
class MulticastRefusalTests {
    private val group = MulticastMembership.of(SocketAddress(IpAddress("239.7.7.21"), Port(9)))

    private fun onAChannel(body: suspend (MulticastDatagramChannel) -> Unit) =
        runTest(timeout = 60.seconds) {
            withContext(Dispatchers.Default) {
                withTimeout(20_000) {
                    val channel = UdpSocket.bindMulticast(LocalPort.Ephemeral, IpFamily.V4)
                    try {
                        body(channel)
                    } finally {
                        channel.close()
                    }
                }
            }
        }

    @Test
    fun anAddressThatIsNoGroupIsSaidToBeNone() =
        onAChannel { channel ->
            val host = MulticastMembership.of(SocketAddress(IpAddress("192.0.2.7"), Port(9)))
            assertEquals(MulticastRefused.Membership.NotAGroup(host), channel.joinGroup(host).refusal())
            assertEquals(MulticastRefused.Membership.NotAGroup(host), channel.leaveGroup(host).refusal())
        }

    @Test
    fun anInterfaceThisHostHasNotIsSaidToBeMissing() =
        onAChannel { channel ->
            val none = ByName("no-such-nic", AroundVpn.Allowed)
            assertEquals(MulticastRefused.Interface.NotFound(none), channel.joinGroup(group.withNetworkInterface(none)).refusal())
            assertEquals(MulticastRefused.Interface.NotFound(none), channel.setOutboundInterface(none).refusal())
        }

    @Test
    fun aSecondJoinAndASecondLeaveSaySo() =
        onAChannel { channel ->
            // A host without a multicast route takes no join at all, and says why in the same way.
            channel.joinGroup(group).orReturn { return@onAChannel assertIs<MulticastRefused>(it).let { } }
            val again = channel.joinGroup(group).refusal()
            assertEquals(MulticastRefused.Membership.AlreadyJoined(group), again)
            assertEquals(FailureKind.wrongCall, again.kind)
            channel.leaveGroup(group).value()
            assertEquals(MulticastRefused.Membership.NotJoined(group), channel.leaveGroup(group).refusal())
        }

    @Test
    fun aClosedChannelChangesNothing() =
        onAChannel { channel ->
            channel.close()
            assertEquals(MulticastRefused.ChannelClosed(MulticastOperation.JoinGroup), channel.joinGroup(group).refusal())
            assertEquals(MulticastRefused.ChannelClosed(MulticastOperation.LeaveGroup), channel.leaveGroup(group).refusal())
            val loopback = channel.setLoopback(MulticastLoopback.Delivered).refusal()
            assertEquals(MulticastRefused.ChannelClosed(MulticastOperation.SetLoopback), loopback)
            assertEquals(FailureKind.stopped, loopback.kind)
        }
}
