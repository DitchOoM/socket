package com.ditchoom.socket.tcp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.internal.seat.Whose
import com.ditchoom.socket.read
import kotlinx.coroutines.runBlocking
import org.conscrypt.Conscrypt
import java.net.InetSocketAddress
import java.nio.channels.SocketChannel
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** [TlsReconnectTests] through Android's TLS engine. On the JVM alone: elsewhere Conscrypt is the platform's own. */
class TlsResumptionConscryptTests {
    @Test
    fun reconnectingResumesTheSessionOnTls13() = reconnectingResumes("TLSv1.3")

    @Test
    fun reconnectingResumesTheSessionOnTls12() = reconnectingResumes("TLSv1.2")

    private fun reconnectingResumes(protocol: String) =
        runBlocking {
            val contexts = TlsClientContexts { SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider()) }
            SessionServer(protocol).use { server ->
                val seen =
                    List(4) { SocketChannel.open(InetSocketAddress("127.0.0.1", server.port)).use { say(it, server.port, contexts) } }
                assertEquals(listOf("Full", "Resumed", "Resumed", "Resumed"), seen, protocol)
            }
        }

    private suspend fun say(
        channel: SocketChannel,
        port: Int,
        contexts: TlsClientContexts,
    ): String {
        val client =
            JvmTlsHandler(
                config = TlsConfig.Insecure,
                hostname = "127.0.0.1",
                port = port,
                rawRead = { buffer, _ -> channel.read(buffer.byteBuffer) },
                rawWrite = { buffer, _ -> channel.write(buffer.byteBuffer) },
                contexts = contexts,
            )
        client.handshake(10.seconds)
        val hi = BufferFactory.Default.allocate(2)
        hi.writeString("hi")
        hi.resetForRead()
        client.wrap(hi.unwrapFully() as BaseJvmBuffer, 10.seconds)
        return client.unwrap(10.seconds, Whose.Callers).let { it.readString(it.remaining()) }
    }
}
