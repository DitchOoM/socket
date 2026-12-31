@file:OptIn(InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.benchmark.native

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.decode.DeclaresDecodeCost
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.PlatformTcpListener
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** What this file's connections and servers belong to: nothing ends it, each leaves it when it ends. */
private val tcpOwner = ConnectionScope(CoroutineScope(SupervisorJob()))

/** A message of [payload] bytes: on the wire a 4-byte total, a 4-byte id, then the payload (left as the buffer had it). */
internal class Blob(
    val id: Int,
    val payload: Int,
)

internal object BlobCodec :
    Codec<Blob>,
    FrameDetector,
    DeclaresDecodeCost {
    private const val HEADER = 8
    private const val FILLER = 0x7272727272727272L
    override val wireSize: WireSize = WireSize.atLeast(HEADER.bytes)
    override val decodeCost: DecodeCost = DecodeCost.Parse

    override fun encode(
        buffer: WriteBuffer,
        value: Blob,
        context: EncodeContext,
    ) {
        buffer.writeInt(HEADER + value.payload)
        buffer.writeInt(value.id)
        repeat(value.payload / Long.SIZE_BYTES) { buffer.writeLong(FILLER) }
    }

    override fun wireSize(
        value: Blob,
        context: EncodeContext,
    ): WireSize = WireSize.exact((HEADER + value.payload).bytes)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Blob {
        val total = buffer.readInt()
        val id = buffer.readInt()
        buffer.position(buffer.position() + total - HEADER)
        return Blob(id, total - HEADER)
    }

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize =
        if (stream.available() < baseOffset + 4) FrameSize.NeedsMoreData else FrameSize.declared(0, stream.peekInt(baseOffset).toLong())
}

/** A closed-loop TCP echo of one codec message of [payload] bytes: sent, received by the server's `receive(codec)`, sent back, received. */
internal class TcpCodecEcho(
    private val payload: Int,
) : Bench("tcpCodecEcho$payload", Bench.Kind.Latency) {
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var server: TcpListener
    private lateinit var client: TcpConnection
    private val message = Blob(1, payload)

    override suspend fun setUp(config: Config) {
        server = tcpOwner.bindTcp(BindTo.loopback(LocalPort.Ephemeral), ServerTls.Plaintext).orReturn { error("not bound: $it") }
        serverScope.launch { server.serve { echo(this) } }
        client = tcpOwner.connectTcp(Dial("127.0.0.1", server.port), ClientTls.Plaintext).orReturn { error("no connection: $it") }
    }

    override suspend fun tearDown() {
        client.close()
        server.stopAccepting()
        serverScope.cancel()
    }

    override suspend fun op() {
        client.queue(message, BlobCodec).orReturn { error("send failed: $it") }
        client.read(BlobCodec) { it.payload }.orReturn { error("receive failed: $it") }
    }

    private suspend fun echo(peer: TcpConnection) {
        try {
            while (true) {
                val got = peer.read(BlobCodec) { it }.fold({ it }, { break })
                peer.queue(got, BlobCodec).fold({ }, { break })
            }
        } catch (_: Exception) {
            // Teardown closed the connection.
        } finally {
            peer.close()
        }
    }
}

/** [TcpCodecEcho] against the `--serve` process's codec echo on its port + 3: the wire between two machines, both ends' `receive(codec)`. */
internal class WireTcpCodecEcho(
    private val payload: Int,
) : WireBench("wireTcpCodecEcho$payload", Kind.Latency) {
    private lateinit var client: TcpConnection
    private val message = Blob(1, payload)

    override suspend fun setUp(config: Config) {
        val (host, port) = config.peer()
        client = tcpOwner.connectTcp(Dial(host, port + 3), ClientTls.Plaintext).orReturn { error("no tcp connection: $it") }
    }

    override suspend fun tearDown() {
        client.close()
    }

    override suspend fun op() {
        client.queue(message, BlobCodec).orReturn { error("send failed: $it") }
        client.read(BlobCodec) { it.payload }.orReturn { error("receive failed: $it") }
    }
}

/** The far end of [WireTcpCodecEcho]: every message received with the codec is sent back. */
internal suspend fun serveCodecEcho(
    bind: String?,
    port: Int,
) {
    val tcp = tcpOwner.bindTcp(BindTo.at(IpAddress(bind ?: "::"), Port(port)), ServerTls.Plaintext).orReturn { error("tcp codec echo not bound: $it") }
    tcp.serve {
        val peer = this
        try {
            while (true) {
                val got = peer.read(BlobCodec) { it }.fold({ it }, { break })
                peer.queue(got, BlobCodec).fold({ }, { break })
            }
        } finally {
            peer.close()
        }
    }
}
