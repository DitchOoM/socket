@file:OptIn(ExperimentalForeignApi::class, ExperimentalDatagramApi::class)

package com.ditchoom.udp

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.BindTo
import com.ditchoom.address.InterfaceIndex
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.runBlocking
import platform.posix.RLIMIT_NOFILE
import platform.posix.close
import platform.posix.dup
import platform.posix.getrlimit
import platform.posix.rlimit
import platform.posix.setrlimit
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** What Darwin refuses, or takes for something else, is told as what it is. */
class AppleUdpRefusalsTests {
    /** An IPv4 join names its interface by an address, and an interface that has none reads as 0, the kernel's word for its default one. */
    @Test
    fun aGroupIsNotJoinedOnTheDefaultInterfaceInsteadOfOneThatHasNoIpv4Address() =
        runBlocking<Unit> {
            val channel = UdpSocket.bindMulticast(LocalPort.Ephemeral, IpFamily.V4)
            try {
                val group = SocketAddress(IpAddress("239.7.7.7"), Port(9))
                assertIs<MulticastRefused.Interface.NotFound>(
                    channel
                        .joinGroup(
                            MulticastMembership
                                .of(
                                    group,
                                ).withNetworkInterface(
                                    MulticastInterface.ByIndex(InterfaceIndex(NO_INTERFACE.toLong()), AroundVpn.Allowed),
                                ),
                        ).refusal(),
                )
                assertIs<MulticastRefused.Interface.NotFound>(
                    channel
                        .setOutboundInterface(
                            MulticastInterface.ByIndex(InterfaceIndex(NO_INTERFACE.toLong()), AroundVpn.Allowed),
                        ).refusal(),
                )
            } finally {
                channel.close()
            }
        }

    /** A socket needs descriptors for itself and for its receive's wake: whichever finds none left, the bind says that none was left. */
    @Test
    fun aBindThatRunsOutOfDescriptorsAnywhereIsARefusedBind() =
        withFewDescriptors { taken ->
            // With none left the socket itself is refused, with one or two the pipe of its wake is.
            for (left in 0..2) {
                val refused = assertFailsWith<UdpBindException>("$left left") { bindAndClose() }
                assertIs<UdpBindError.SocketUnavailable>(refused.error)
                close(taken.removeLast())
            }
        }

    private fun bindAndClose() = runBlocking { UdpSocket.bind(BindTo.loopback(LocalPort.Ephemeral)).close() }

    /** Runs [block] with every descriptor this process may open taken; it closes some of `taken`, the rest are closed after it. */
    private fun withFewDescriptors(block: (taken: MutableList<Int>) -> Unit) =
        memScoped {
            val was = alloc<rlimit>()
            check(getrlimit(RLIMIT_NOFILE, was.ptr) == 0)
            val now = alloc<rlimit>()
            now.rlim_max = was.rlim_max
            now.rlim_cur = (openDescriptorCount() + 64).convert()
            // Loads whatever a first bind loads, while there are descriptors for it.
            bindAndClose()
            val taken = ArrayList<Int>()
            try {
                check(setrlimit(RLIMIT_NOFILE, now.ptr) == 0)
                while (true) {
                    val fd = dup(0)
                    if (fd < 0) break
                    taken += fd
                }
                block(taken)
            } finally {
                setrlimit(RLIMIT_NOFILE, was.ptr)
                taken.forEach { close(it) }
            }
        }

    private companion object {
        const val NO_INTERFACE = 1_000_000
    }
}
