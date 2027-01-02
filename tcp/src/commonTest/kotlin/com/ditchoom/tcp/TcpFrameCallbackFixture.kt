@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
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
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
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
    private val onLook: (available: Int) -> Unit = {},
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
    ): WireSize {
        // The size of the last value's frame is kept: a codec that states a size per send must not allocate one per send.
        val kept = lastSize
        if (lastPayload == value.payload && kept != null) return kept
        return WireSize.exact((HEADER + value.payload).bytes).also {
            lastPayload = value.payload
            lastSize = it
        }
    }

    private var lastPayload = -1
    private var lastSize: WireSize? = null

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
    ): FrameSize {
        onLook(stream.available())
        return frameSizeOf(stream, baseOffset)
    }

    private fun frameSizeOf(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize =
        if (stream.available() < baseOffset + 4) FrameSize.NeedsMoreData else FrameSize.declared(0, stream.peekInt(baseOffset).toLong())

    companion object {
        const val HEADER = 8
    }
}

/** The simulated network a [Wire] runs over, and the scope that runs the server's accept on it: both are the test's own, on its virtual time. */
internal class VirtualWire(
    val net: FakeNetwork,
    val scope: TestScope,
)

/**
 * A bound server on loopback, observed as [config] says, whose first accepted connection is [served]; [client] is connected to it.
 * [served] stays open until [close]. With [virtual] the pair runs on that simulated network (nothing real, no clock but the test's);
 * without it, on the platform's own sockets.
 */
internal class Wire(
    private val config: TransportConfig,
    private val virtual: VirtualWire? = null,
) {
    private var server: TcpListener? = null
    private var virtualServer: PlatformTcpListener? = null
    private val accepted = CompletableDeferred<TcpConnection>()
    private var serving: Job? = null
    lateinit var client: TcpClientEngine
        private set
    lateinit var served: TcpConnection
        private set

    suspend fun open(clientConfig: TransportConfig = config) {
        if (virtual != null) {
            val net = virtual.net
            val listener = net.server(config)
            virtualServer = listener
            val flow = net.bindLoopback(listener)
            serving = virtual.scope.launch { flow.collect { accepted.complete(it.asTestConnection()) } }
            client = net.client(clientConfig)
            client.open(Dial(FAKE_SERVER, listener.port()))
            served = withTimeout(10.seconds) { accepted.await() }
            return
        }
        val bound = TcpListener.bindLoopback(0, config).orReturn { error("not bound: $it") }
        server = bound
        serving =
            CoroutineScope(Dispatchers.Default).launch {
                bound.serve {
                    accepted.complete(this)
                    awaitCancellation()
                }
            }
        client = TcpConnection.allocate(clientConfig)
        client.open(Dial(LOOPBACK_V4, bound.port))
        served = withTimeout(10.seconds) { accepted.await() }
    }

    suspend fun close() {
        client.close()
        serving?.cancel()
        server?.stopAccepting()
        if (virtualServer != null) {
            served.closeInBackground()
            virtualServer?.close()
        }
    }
}

/**
 * Queues [value], or ends the connection with the reason: a queue may refuse ([TcpReply.trySend] is `Busy` while the socket still has the
 * replies before), and a refusal nobody looks at is a peer that waits for its answer until the test's own limit.
 */
internal fun TcpReply.queue(
    value: Tick,
    codec: TickCodec,
) = trySend(value, codec).orReturn { error("reply ${value.id} was not queued: $it") }

internal fun leakedConfig(): TransportConfig = TransportConfig.Default.leaked()
