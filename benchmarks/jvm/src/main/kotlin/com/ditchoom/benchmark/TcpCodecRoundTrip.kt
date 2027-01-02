@file:OptIn(InternalIoApi::class, InternalSocketApi::class)

package com.ditchoom.benchmark

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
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
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Level
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown
import java.util.concurrent.TimeUnit

/** What this file's connections and servers belong to: nothing ends it, each leaves it when it ends. */
private val tcpOwner = ConnectionScope(CoroutineScope(SupervisorJob()))

/** A message of [payload] bytes: a 4-byte total, a 4-byte id, then the payload. */
private class Blob(
    val id: Int,
    val payload: Int,
)

private object BlobCodec : Codec<Blob>, FrameDetector {
    private const val HEADER = 8
    private const val FILLER = 0x7272727272727272L
    override val wireSize: WireSize = WireSize.atLeast(HEADER.bytes)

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

/**
 * A closed-loop TCP echo of one codec message of [payload] bytes, received by `read(codec)` at both ends: frames above one
 * read's size straddle reads, the case S6 (a `StreamProcessor` over the held runs) is for. The same shape as the native `tcpCodecEcho`.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
open class TcpCodecRoundTrip {
    @Param("56", "65536", "262144")
    var payload: Int = 0

    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var server: TcpListener
    private lateinit var client: TcpConnection
    private lateinit var message: Blob

    @Setup(Level.Trial)
    fun setUp() {
        message = Blob(1, payload)
        runBlocking {
            server = tcpOwner.bindTcp(BindTo.loopback(LocalPort.Ephemeral), ServerTls.Plaintext).orReturn { error("not bound: $it") }
            serverScope.launch { server.serve { echo(this) } }
            client = tcpOwner.connectTcp(Dial("127.0.0.1", server.port), ClientTls.Plaintext).orReturn { error("no connection: $it") }
        }
    }

    @TearDown(Level.Trial)
    fun tearDown() {
        runBlocking {
            client.close(Shutdown.DEFAULT_WITHIN)
            server.stopAccepting()
        }
        serverScope.cancel()
    }

    @Benchmark
    fun roundTrip(): Int =
        runBlocking {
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
            // Trial teardown closed the connection.
        } finally {
            peer.close(Shutdown.DEFAULT_WITHIN)
        }
    }
}
