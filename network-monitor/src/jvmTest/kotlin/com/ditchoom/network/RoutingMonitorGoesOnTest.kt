package com.ditchoom.network

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * The reader of the FFM monitor goes on after an error its socket tells once, as netlink tells `ENOBUFS` when a burst of changes
 * overran it. A connected UDP socket stands in for the netlink one, whose overrun needs a network namespace (the harness in
 * `test-harness/netns` has that case): it tells the refusal of its peer's port once, on the next `recv`, and works on.
 */
class RoutingMonitorGoesOnTest {
    private val os = System.getProperty("os.name").orEmpty().lowercase()

    /** `ECONNREFUSED`, told where a netlink socket would tell `ENOBUFS`. */
    private val refused =
        when {
            os.contains("linux") -> 111
            os.contains("mac") -> 61
            else -> 0
        }

    @Test
    fun anErrorToldOnceIsAChangeAndNotTheEnd() {
        if (refused == 0) {
            println("[TEST-SKIPPED] site=RoutingMonitorGoesOnTest reason=host-has-no-routing-socket detail=os.name=$os")
            return
        }
        DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).use { peer ->
            val socket = StandInSocket(peer.localPort)
            val monitor = StandInMonitor(socket, PassingErrnos(nothingThere = 0, messagesLost = refused))
            try {
                runBlocking {
                    withTimeout(10.seconds) {
                        // The peer's port is closed only for this send, which its host refuses.
                        val port = peer.localPort
                        peer.close()
                        socket.send()
                        monitor.observationCount.first { it == 1L }
                        DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), port)).use { again ->
                            again.send(DatagramPacket(ByteArray(1), 1, InetAddress.getLoopbackAddress(), socket.port))
                            assertEquals(2L, monitor.observationCount.first { it > 1L })
                        }
                    }
                }
            } finally {
                monitor.close()
            }
        }
    }

    private class StandInMonitor(
        private val socket: StandInSocket,
        private val errnos: PassingErrnos,
    ) : FfmRoutingSocketNetworkMonitor() {
        override val passing: PassingErrnos get() = errnos

        init {
            start()
        }

        override fun openRoutingSocket(): Int = socket.fd
    }

    /** A UDP socket made by libc and connected to [peerPort] on loopback. The monitor it is given to closes it. */
    private class StandInSocket(
        peerPort: Int,
    ) {
        val fd: Int = SOCKET.invokeWithArguments(AF_INET, SOCK_DGRAM, 0) as Int

        val port: Int =
            Arena.ofConfined().use { arena ->
                val address = arena.allocate(SOCKADDR_IN)
                // The family is a short on Linux; on macOS a length byte comes first.
                if (System.getProperty("os.name").lowercase().contains("mac")) {
                    address.set(JAVA_BYTE, 0, SOCKADDR_IN.toByte())
                    address.set(JAVA_BYTE, 1, AF_INET.toByte())
                } else {
                    address.set(JAVA_BYTE, 0, AF_INET.toByte())
                }
                address.set(JAVA_BYTE, 2, (peerPort shr 8).toByte())
                address.set(JAVA_BYTE, 3, peerPort.toByte())
                address.set(JAVA_BYTE, 4, 127)
                address.set(JAVA_BYTE, 7, 1)
                check(CONNECT.invokeWithArguments(fd, address, SOCKADDR_IN.toInt()) == 0) { "connect() failed" }
                val length = arena.allocate(JAVA_INT.byteSize())
                length.set(JAVA_INT, 0, SOCKADDR_IN.toInt())
                check(NAME.invokeWithArguments(fd, address, length) == 0) { "getsockname() failed" }
                (address.get(JAVA_BYTE, 2).toInt() and 0xff shl 8) or (address.get(JAVA_BYTE, 3).toInt() and 0xff)
            }

        fun send() =
            Arena.ofConfined().use { arena ->
                check(SEND.invokeWithArguments(fd, arena.allocate(1), 1L, 0) == 1L) { "send() failed" }
            }
    }

    private companion object {
        const val AF_INET = 2
        const val SOCK_DGRAM = 2
        const val SOCKADDR_IN = 16L

        fun libc(
            name: String,
            desc: FunctionDescriptor,
        ) = Linker.nativeLinker().let { it.downcallHandle(it.defaultLookup().find(name).orElseThrow(), desc) }

        val SOCKET = libc("socket", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT))
        val CONNECT = libc("connect", FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT))
        val NAME = libc("getsockname", FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS))
        val SEND = libc("send", FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT))
    }
}
