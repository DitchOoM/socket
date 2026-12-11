package com.ditchoom.quic.quiche.core.testing

import java.net.InetSocketAddress
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.DatagramChannel

/** What an echo does with its nth datagram, counted from 1: loses it, holds it until the next one, or echoes it. */
internal class Script(
    val lose: Set<Int> = emptySet(),
    val hold: Set<Int> = emptySet(),
)

/** A loopback UDP echo on a thread of its own that loses or holds the datagrams its [script] names. */
internal class ScriptedEcho(
    private val script: Script,
) : AutoCloseable {
    private val server = DatagramChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
    private val thread = Thread(::serve, "scripted-echo").apply { start() }

    val address: InetSocketAddress = server.localAddress as InetSocketAddress

    private fun serve() {
        val bytes = ByteBuffer.allocate(MAX_DATAGRAM_BYTES)
        var held: Held = Held.Nothing
        var nth = 0
        try {
            while (true) {
                bytes.clear()
                val from = server.receive(bytes) ?: continue
                bytes.flip()
                nth++
                when (nth) {
                    in script.lose -> Unit
                    in script.hold -> held = Held.Datagram(ByteBuffer.allocate(bytes.remaining()).put(bytes).flip(), from)
                    else -> {
                        when (val h = held) {
                            is Held.Datagram -> server.send(h.bytes, h.from)
                            is Held.Nothing -> Unit
                        }
                        held = Held.Nothing
                        server.send(bytes, from)
                    }
                }
            }
        } catch (closed: ClosedChannelException) {
            // The test ended.
        }
    }

    override fun close() {
        server.close()
        thread.join(RUN_LIMIT_SECONDS * 1_000)
    }

    private sealed interface Held {
        data object Nothing : Held

        class Datagram(
            val bytes: ByteBuffer,
            val from: SocketAddress,
        ) : Held
    }

    companion object {
        /** How long a test against the echo may run: a client that waits without bound fails at this instead of hanging. */
        const val RUN_LIMIT_SECONDS = 10L
        private const val MAX_DATAGRAM_BYTES = 1500
    }
}
