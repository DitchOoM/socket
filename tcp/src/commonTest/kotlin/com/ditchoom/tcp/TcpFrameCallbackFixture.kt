@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.ViewCodec
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.decode.DeclaresDecodeCost
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TcpClientConnection
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TcpListener
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/** A frame: a 4-byte total, a 4-byte id, then filler. The one object a codec decodes into, reused: a borrowed view. */
internal class Tick {
    var id = 0
    var payload = 0
}

/**
 * [Tick]s on the wire as a [ViewCodec]: it decodes into one reused object, so a callback that keeps the value past its return
 * would see the next frame's. [wireSize] and [decodeCost] are what the codec says of itself, so a test places frames by them.
 */
internal class TickCodec(
    override val wireSize: WireSize = WireSize.atLeast(HEADER.bytes),
    override val decodeCost: DecodeCost = DecodeCost.Parse,
    private val onDecode: () -> Unit = {},
) : Codec<Tick>,
    ViewCodec<Tick>,
    FrameDetector,
    DeclaresDecodeCost {
    private val reused = Tick()

    override fun encode(
        buffer: WriteBuffer,
        value: Tick,
        context: EncodeContext,
    ) {
        buffer.writeInt(HEADER + value.payload)
        buffer.writeInt(value.id)
        repeat(value.payload) { buffer.writeByte(0) }
    }

    override fun wireSize(
        value: Tick,
        context: EncodeContext,
    ): WireSize = WireSize.exact((HEADER + value.payload).bytes)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Tick {
        val total = buffer.readInt()
        reused.id = buffer.readInt()
        reused.payload = total - HEADER
        buffer.position(buffer.position() + total - HEADER)
        onDecode()
        return reused
    }

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize =
        if (stream.available() < baseOffset + 4) FrameSize.NeedsMoreData else FrameSize.declared(0, stream.peekInt(baseOffset).toLong())

    companion object {
        const val HEADER = 8
    }
}

/** A listener on loopback whose first accepted connection is [served]; the client is connected to it. */
internal class Wire(
    val config: TransportConfig,
) {
    private val server = TcpListener.allocate(config)
    private val accepted = CompletableDeferred<TcpConnection>()
    private var serving: Job? = null
    lateinit var client: TcpClientConnection
        private set
    lateinit var served: TcpConnection
        private set

    suspend fun open(clientConfig: TransportConfig = config) {
        val flow = server.bindLoopback()
        serving = CoroutineScope(Dispatchers.Default).launch { flow.collect { accepted.complete(it) } }
        client = TcpConnection.allocate(clientConfig)
        client.open(server.port(), LOOPBACK_V4)
        served = withTimeout(10.seconds) { accepted.await() }
    }

    suspend fun close() {
        client.close()
        if (accepted.isCompleted) served.close()
        server.close()
        serving?.cancel()
    }
}

internal fun leakedConfig(): TransportConfig = TransportConfig.Default.leaked()
