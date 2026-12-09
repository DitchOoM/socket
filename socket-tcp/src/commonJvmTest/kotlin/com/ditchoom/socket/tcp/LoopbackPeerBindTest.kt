package com.ditchoom.socket.tcp

import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Why the JVM tests' blocking peers bind loopback, not the wildcard: on macOS a second socket (another process's, with
 * SO_REUSEADDR, as the JDK sets it there) may bind 127.0.0.1 to a port a wildcard listener holds, and being more
 * specific it takes every connection to 127.0.0.1 on that port; the peer never sees it. A peer bound to loopback
 * cannot have its port bound again.
 */
class LoopbackPeerBindTest {
    @Test
    fun aPeerBoundToLoopbackCannotHaveItsPortTakenByAnotherLoopbackBind() {
        ServerSocket(0, 50, PEER_ADDRESS).use { peer ->
            ServerSocket().use { other ->
                other.reuseAddress = true
                assertFailsWith<BindException> { other.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), peer.localPort)) }
            }
        }
    }

    private companion object {
        val PEER_ADDRESS: InetAddress = InetAddress.getLoopbackAddress()
    }
}
