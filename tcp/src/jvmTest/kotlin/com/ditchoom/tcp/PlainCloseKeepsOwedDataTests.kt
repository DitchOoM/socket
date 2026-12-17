@file:OptIn(InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.io.write
import com.ditchoom.tcp.internal.seat.GOODBYE_LIMIT
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** A close with writes still owed to a plain connection's slow reader sends every byte and then the FIN, whatever the wait. */
class PlainCloseKeepsOwedDataTests {
    private class Message(
        val size: Int,
    ) : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(size.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeInt(value)
            repeat(size - 4) { buffer.writeByte(value.toByte()) }
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readInt().also { buffer.position(buffer.position() + size - 4) }
    }

    @Test
    fun aReaderSlowerThanTheGoodbyeLimitGetsEveryByteThenTheFin() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
                val accepting = async(Dispatchers.IO) { listener.accept() }
                val client =
                    ClientSocket
                        .connect(
                            "127.0.0.1",
                            listener.localPort,
                            TransportConfig.Default.withSendBudget(SendBudget(highBytes = 64 shl 20, lowBytes = 16 shl 20)),
                        ).fold({ it }, { why -> error("no connection: $why") })
                val peer = withTimeout(HANG_GUARD) { accepting.await() }
                peer.use {
                    val codec = Message(MESSAGE_BYTES)
                    repeat(OWED_MESSAGES) { client.write(it, codec).fold({ }, { why -> error("not owed: $why") }) }
                    client.close()
                    // The peer reads nothing while a goodbye's whole limit passes, and a second more.
                    delay(GOODBYE_LIMIT + 1.seconds)
                    val total =
                        withContext(Dispatchers.IO) {
                            withTimeout(HANG_GUARD) {
                                val into = ByteArray(1 shl 16)
                                var sum = 0L
                                while (true) {
                                    val n = peer.getInputStream().read(into)
                                    if (n < 0) break
                                    sum += n
                                }
                                sum
                            }
                        }
                    assertEquals(OWED_MESSAGES.toLong() * MESSAGE_BYTES, total)
                }
            }
        }

    private companion object {
        val HANG_GUARD = 60.seconds
        const val MESSAGE_BYTES = 4096

        /** 32 MiB: more than the connection's buffers and the kernel's hold, so it is owed until the peer reads. */
        const val OWED_MESSAGES = 8192
    }
}
