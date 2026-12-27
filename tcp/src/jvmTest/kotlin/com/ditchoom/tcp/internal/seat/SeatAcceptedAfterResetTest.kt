@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.nio.AcceptedOptions
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The seat adopts a channel whose peer wrote 40 bytes and reset before the accept. macOS answers "Invalid argument" to any option set
 * on it: that is [AcceptedOptions.PeerEnded] and the connection is still adopted, its reads giving the 40 bytes and then the reset
 * (macOS and Linux keep the bytes; Windows drops unread bytes at the reset, so there the bytes are not asserted). macOS may hand the
 * connection out before the reset has arrived, so the test waits for the refusal itself before the seat adopts the channel.
 */
class SeatAcceptedAfterResetTest {
    @Test
    fun aPeerThatWroteAndResetBeforeTheAcceptIsAdoptedWithItsBytesThenItsReset() =
        runBlocking {
            ServerSocketChannel.open().use { server ->
                server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                val peer = SocketChannel.open(server.localAddress)
                peer.write(ByteBuffer.wrap(ByteArray(40) { it.toByte() }))
                peer.setOption(StandardSocketOptions.SO_LINGER, 0)
                peer.close()
                val accepted = server.accept()
                if (onMac) awaitTheReset(accepted)
                val link = SeatAcceptedTcpConnection(accepted, TcpConfig.server(TransportConfig.Default.leaked()))
                try {
                    val bytes = ArrayList<Byte>()
                    var end: Any? = null
                    while (end == null) {
                        link.read(Deadline.Within(10.seconds)) { copy() }.fold({ chunk ->
                            while (chunk.remaining() > 0) bytes += chunk.readByte()
                        }, { end = it })
                    }
                    if (!System.getProperty("os.name").startsWith("Windows")) assertEquals(List(40) { it.toByte() }, bytes)
                    assertEquals(End.PeerReset::class, end!!::class, "then the reset, not $end")
                    // Where the system refuses options on a reset socket, the refusal is typed, not thrown.
                    if (onMac) assertIs<AcceptedOptions.PeerEnded>(link.optionsOnArrival)
                } finally {
                    link.close()
                }
            }
        }

    private val onMac = System.getProperty("os.name").startsWith("Mac")

    /** Returns once the system refuses an option on [accepted], which macOS does from the moment the peer's reset is there. */
    private suspend fun awaitTheReset(accepted: SocketChannel) =
        withTimeout(10.seconds) {
            while (takesAnOption(accepted)) yield()
        }

    private fun takesAnOption(accepted: SocketChannel): Boolean =
        try {
            accepted.setOption(StandardSocketOptions.TCP_NODELAY, true)
            true
        } catch (_: SocketException) {
            // swallowed-cause-ok: the refusal is the fact this waits for
            false
        }
}
