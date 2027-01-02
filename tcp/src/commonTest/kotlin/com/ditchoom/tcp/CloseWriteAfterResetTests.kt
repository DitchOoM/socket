@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.flush
import com.ditchoom.io.queue
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.flow.first
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * On every platform, the order the kernel leaves open and TLS-truncation tests tripped on: the peer's reset is on the socket before our FIN, and no
 * read has seen it. Loopback delivers an RST before the sender's `close` returns, so after the peer aborts, this socket is in
 * TCP_CLOSE and `shutdown` answers ENOTCONN (af_inet.c inet_shutdown). Our `closeWrite` answers what ended the connection: the reset. So does a
 * write of a value, whether the variable that holds the codec is called a [Codec] or an [Encoder]; `queue` may take the message, and then the
 * flush answers it.
 */
class CloseWriteAfterResetTests {
    @Test
    fun aCloseWriteAfterThePeersResetAnswersTheReset_noReadHavingSeenIt() = afterThePeersReset { closeWrite() }

    private object Number : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(4.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeInt(value)
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readInt()
    }

    private val asEncoder: Encoder<Int> = Number

    @Test
    fun aWriteOfAValueThroughACodecAnswersTheReset() = afterThePeersReset { write(7, Number) }

    @Test
    fun aWriteOfAValueThroughAnEncoderAnswersTheReset() = afterThePeersReset { write(7, asEncoder) }

    @Test
    fun theFlushBehindAQueuedMessageAnswersTheReset() =
        afterThePeersReset {
            queue(7, Number).fold({ flush() }, { Outcome.failed(it) })
        }

    private fun afterThePeersReset(send: suspend TcpConnection.() -> Outcome<Unit, Failure>) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val listener = PlatformTcpListener.allocate()
            val accepted = listener.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val client =
                TcpConnection
                    .connect(
                        Dial("127.0.0.1", listener.port().number),
                        ClientTls.Plaintext,
                        config = TransportConfig.Default.leaked().withConnectTimeout(10.seconds),
                    ).orReturn { error("no connection: $it") }
            try {
                accepted.first().abort()
                awaitResetLanded(client)
                assertEquals<Any>(LinkFailures.peerReset, client.send().fold({ "ok" }, { it }))
            } finally {
                client.closeInBackground()
                listener.close()
            }
        }
}

/**
 * Returns once the peer's reset has reached [client]'s socket, with no read having been made, by what the platform itself reports of that
 * socket (never of its port, which other connections may share): Linux, the socket's own TCP state; the JVM, the channel turning readable on a selector of the test's own; Node and Network.framework,
 * the connection reporting itself closed.
 */
internal expect suspend fun awaitResetLanded(client: TcpConnection)
