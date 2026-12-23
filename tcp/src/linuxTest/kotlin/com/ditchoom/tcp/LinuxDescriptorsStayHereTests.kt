@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import platform.posix.FD_CLOEXEC
import platform.posix.F_GETFD
import platform.posix.fcntl
import platform.posix.getdtablesize
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A program this process starts gets none of the descriptors of the library: one it got would keep a listener's port bound, and a
 * connection open, after they were closed here. Every descriptor of the process is read with `fcntl(fd, F_GETFD)`, whatever it is
 * (a socket, a pipe, an eventfd, a file): none is looked for by kind. A descriptor that is open only for a moment (a file read, the
 * address probe) is not in this test's reach; the build's own check refuses every call that opens one except in the files that wrap them
 * with the flag (rule Z:inherited-descriptor of CoreDefaultsCheck).
 */
class LinuxDescriptorsStayHereTests {
    /** Every open descriptor of this process that a started program would get, by number. */
    private fun inheritedDescriptors(): Set<Int> =
        buildSet {
            for (fd in 0 until getdtablesize()) {
                val flags = fcntl(fd, F_GETFD)
                if (flags >= 0 && flags and FD_CLOEXEC == 0) add(fd)
            }
        }

    @OptIn(ExperimentalDatagramApi::class)
    @Test
    fun noDescriptorGoesToAProgramThisProcessStarts() =
        runTest {
            val before = inheritedDescriptors()
            val server = PlatformTcpListener.allocate()
            val accepted = server.bindLoopback()
            val served = CompletableDeferred<TcpConnection>()
            val serving = launch { accepted.collect { served.complete(it) } }
            val client = TcpConnection.allocate()
            client.open(Dial("127.0.0.1", server.port().number))
            val peer = served.await()
            val datagrams = UdpSocket.bind(BindTo.loopback(LocalPort.Ephemeral))
            val connected = UdpSocket.connect(Dial("127.0.0.1", server.port().number))
            val left = inheritedDescriptors() - before
            connected.close()
            datagrams.close()
            client.close()
            peer.close()
            server.close()
            serving.cancel()
            assertEquals(
                emptySet(),
                left,
                "descriptors of a listener, an accepted connection, a client, a bound and a connected datagram channel, and the ring",
            )
        }
}
