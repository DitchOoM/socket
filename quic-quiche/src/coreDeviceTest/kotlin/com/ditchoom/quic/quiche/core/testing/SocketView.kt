package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.toPathKey
import com.ditchoom.quic.quiche.link.LinkBatchIo
import com.ditchoom.quic.quiche.link.channelOf
import kotlin.test.assertNotSame
import kotlin.test.fail

/** What a test can see of a client socket on either stack: what it is bound to, and whether it was replaced. */
internal sealed interface SocketView {
    fun identity(): Any

    fun local(): Any

    fun assertReplaced(before: Any)

    /** A client on an engine's links: the channel under the carrying link on the JDK engine, the descriptor on qnet's. */
    class Link(
        private val io: LinkBatchIo,
    ) : SocketView {
        override fun identity(): Any =
            when (val waits = io.carryingWaits()) {
                is LinkWaits.Channel -> channelOf(waits)
                is LinkWaits.Readiness -> waits.fd
                else -> fail("no identity of $waits")
            }

        override fun local(): Any =
            when (val waits = io.carryingWaits()) {
                is LinkWaits.Channel -> ((channelOf(waits) as java.nio.channels.NetworkChannel).localAddress as java.net.InetSocketAddress).toPathKey()
                else -> io.carryingLocal()
            }

        /** The kernel may hand the new socket the old one's number; a channel is told apart by identity. */
        override fun assertReplaced(before: Any) {
            if (before is Int) return
            assertNotSame(before, identity(), "a new socket carries the connection")
        }
    }

    companion object {
        fun of(io: DatagramBatchIo): SocketView =
            when (io) {
                is LinkBatchIo -> Link(io)
                else -> fail("no view of ${io::class}")
            }
    }
}
