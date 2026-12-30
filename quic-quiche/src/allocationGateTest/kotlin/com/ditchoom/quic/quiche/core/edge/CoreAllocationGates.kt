@file:OptIn(ExperimentalDatagramApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.allocation.Rig
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.InternalDatagramLoopApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * The core's allocation gates on Android (ART) and Kotlin/Native: one operation of each kind the public path repeats, run
 * in rounds after warm-up and counted by this platform's [platformAllocationGate], which holds the pins measured on it.
 * The JVM's own gates (`coreAllocationTest`) count the same operations per thread with HotSpot's counter.
 */
class CoreAllocationGates {
    private val gate = platformAllocationGate()

    @Test
    fun anEchoOnOneStream() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val client = connectCore(realClock, server.port, factory = BufferPool.io, loops = realClock.loops)
                val stream = client.connection.openStream()
                val payload = payloadOf(ECHO_PAYLOAD)
                gate.check(
                    CoreGate.OneStreamEcho,
                    object : Rig(ECHOES) {
                        override suspend fun op() = roundTrip(stream, payload)
                    },
                )
                client.connection.close(QuicError.NoError)
            }
        }

    @Test
    fun aDatagramEcho() =
        recordedBlocking {
            val on = coreTestOptions.withDatagrams(DatagramSupport.Enabled())
            withCoreServer(realClock, options = on.forServer(), onConnection = { echoDatagrams(it.datagramChannel()) }) { server ->
                val client = connectCore(realClock, server.port, factory = BufferPool.io, options = on, loops = realClock.loops)
                val channel = client.connection.datagramChannel()
                val payload = payloadOf(ECHO_PAYLOAD)
                gate.check(
                    CoreGate.DatagramEcho,
                    object : Rig(ECHOES) {
                        override suspend fun op() = datagramRoundTrip(channel, payload)
                    },
                )
                client.connection.close(QuicError.NoError)
            }
        }

    /** The same echo through the public path: `send(bytes)` and the scoped `read` of the reply, which the internal gate above never reaches. */
    @Test
    fun aPublicEchoOnOneStream() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val client = connectCore(realClock, server.port, factory = BufferPool.io, loops = realClock.loops)
                val (send, receive) =
                    client.connection
                        .public()
                        .open()
                        .getOrElse { fail("not opened: $it") }
                val payload = payloadOf(ECHO_PAYLOAD)
                gate.check(
                    CoreGate.PublicOneStreamEcho,
                    object : Rig(ECHOES) {
                        override suspend fun op() = publicRoundTrip(send, receive, payload)
                    },
                )
                send.closeWrite()
                client.connection.close(QuicError.NoError)
            }
        }

    /** A 1 KiB value encoded in place into the stream's send queue: the public path's send of a value. */
    @Test
    fun aValueSendOfOneKib() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { drain(it) }) { server ->
                val client = connectCore(realClock, server.port, factory = BufferPool.io, loops = realClock.loops)
                val stream =
                    client.connection
                        .public()
                        .open()
                        .getOrElse { fail("not opened: $it") }
                val source = payloadOf(VALUE_SEND)
                gate.check(
                    CoreGate.ValueSend,
                    object : Rig(VALUE_SENDS) {
                        override suspend fun op() = valueSend(stream, source)
                    },
                )
                client.connection.close(QuicError.NoError)
            }
        }

    /**
     * A 12 B value echoed with `send(value, codec)` and `receive(codec, maxFrameBytes)` on both sides, one at a time: each
     * receive waits for its frame (unified-io A5, the JVM's FrameReceiveAllocationTests ping-pong).
     */
    @Test
    fun aFrameEcho() = frameEchoes(CoreGate.FrameEcho, batch = 1)

    /** [FRAME_BATCH] values sent before their echoes are read, so most receives find their frame held already. */
    @Test
    fun aBatchOfFrameEchoesPipelined() = frameEchoes(CoreGate.FrameEchoesPipelined, batch = FRAME_BATCH)

    private fun frameEchoes(
        which: CoreGate,
        batch: Int,
    ) = recordedBlocking {
        withCoreServer(realClock, onConnection = { echoFrames(it) }) { server ->
            val client = connectCore(realClock, server.port, factory = BufferPool.io, loops = realClock.loops)
            val (send, receive) =
                client.connection
                    .public()
                    .open()
                    .getOrElse { fail("not opened: $it") }
            gate.check(
                which,
                object : Rig(FRAME_ECHOES / batch) {
                    override suspend fun op() = frameEcho(send, receive, batch)
                },
            )
            send.closeWrite()
            client.connection.close(QuicError.NoError)
        }
    }

    /**
     * A caller's buffer with neither an address nor an array (a slice behind an interface) is copied into wire memory
     * byte by index: every byte lands at its offset, the byte after is untouched, the caller's position and limit stay.
     */
    @Test
    fun anIndexedCopyLandsEveryByteAndLeavesTheCallersBuffer() {
        val (memory, source) = indexedCopyParts()
        for (length in COPY_LENGTHS) {
            for (i in 0 until COPY_MEMORY step 4) memory.putInt(i, 0)
            memory.copyIn(source, length, TO_OFFSET)
            assertEquals(FROM, source.position(), "the caller's position")
            assertEquals(COPY_MEMORY - SLICE_TAIL, source.limit(), "the caller's limit")
            for (i in 0 until length) {
                val expected = (SLICED + FROM + i).toByte().toInt() and 0xFF
                if (memory.byteAt(TO_OFFSET + i) != expected) fail("byte $i of $length: ${memory.byteAt(TO_OFFSET + i)} != $expected")
            }
            assertEquals(0, memory.byteAt(TO_OFFSET + length), "the byte after $length copied")
        }
        memory.free()
    }

    @Test
    fun anIndexedCopy() =
        recordedBlocking {
            val (memory, source) = indexedCopyParts()
            gate.check(
                CoreGate.IndexedCopy,
                object : Rig(COPIES) {
                    override suspend fun op() = memory.copyIn(source, INDEXED_COPY, TO_OFFSET)
                },
            )
            assertEquals(FROM, source.position(), "the caller's position")
            memory.free()
        }

    /** Wire memory, and a caller's source that has neither address nor array, positioned at [FROM] of a slice. */
    private fun indexedCopyParts(): Pair<NativeBytes, ReadBuffer> {
        val memory =
            when (val made = NativeBytes.of(BufferPool.io.allocate(COPY_MEMORY.bytes))) {
                is Addressed.Native -> made.bytes
                is Addressed.NotAddressable -> fail("network memory without an address")
            }
        val heap = BufferFactory.managed().allocate((COPY_MEMORY + SLICED).bytes)
        for (i in 0 until COPY_MEMORY + SLICED) heap.writeByte(i.toByte())
        heap.position(SLICED)
        heap.setLimit(COPY_MEMORY + SLICED - SLICE_TAIL)
        val source: ReadBuffer = Indexed(heap.slice())
        source.position(FROM)
        assertTrue(
            source.nativeMemoryAccess == null && source.managedMemoryAccess == null,
            "the source has neither an address nor an array",
        )
        return memory to source
    }

    /** A buffer seen only through [ReadBuffer]: no address and no array reach the copy. */
    private class Indexed(
        inner: ReadBuffer,
    ) : ReadBuffer by inner

    private suspend fun drain(connection: CoreConnection) {
        connection.acceptEachStream { stream ->
            while (true) {
                when (val read = stream.read(10.seconds).bufferOrNull()) {
                    is ReadBuffer -> read.freeIfNeeded()
                    else -> break
                }
            }
            stream.close()
        }
    }

    private suspend fun echoFrames(connection: CoreConnection) {
        connection.public().acceptEachStream {
            val (send, receive) = this as QuicStream
            while (true) {
                val tick = receive.read(TickCodec, FRAME_BOUND.bytes) { tick: Tick -> tick }.getOrElse { break }
                send.queue(tick, TickCodec)
            }
            send.closeWrite()
        }
    }

    private suspend fun echoDatagrams(channel: CoreDatagramChannel) {
        // The block-scoped view is lent for the block only, so the echo copies into one buffer kept for the whole loop and sends after.
        val echo = BufferPool.io.allocate(ECHO_PAYLOAD.bytes)
        try {
            while (true) {
                val step =
                    channel.receive { datagram ->
                        echo.resetForWrite()
                        echo.write(datagram.unguarded())
                        echo.resetForRead()
                    }
                if (step is DatagramReceipt.Closed) return
                channel.send(echo)
            }
        } finally {
            echo.freeIfNeeded()
        }
    }

    private companion object {
        const val ECHO_PAYLOAD = 64
        const val ECHOES = 2_000
        const val VALUE_SEND = 1_024
        const val VALUE_SENDS = 2_000
        const val COPY_MEMORY = 64 * 1024 + 64
        const val SLICED = 7
        const val SLICE_TAIL = 16
        const val FROM = 3
        const val TO_OFFSET = 5
        const val INDEXED_COPY = 1_200
        const val COPIES = 2_000
        const val FRAME_ECHOES = 4_096
        const val FRAME_BATCH = 32
        val COPY_LENGTHS = intArrayOf(1, 64, 1_200, 16 * 1024, COPY_MEMORY - SLICE_TAIL - FROM)
    }
}

/** An operation a gate counts, by what it is. */
internal enum class CoreGate(
    val label: String,
) {
    OneStreamEcho("64 B echo on one stream"),
    PublicOneStreamEcho("64 B echo on one stream, public send and scoped read"),
    DatagramEcho("64 B datagram echo"),
    ValueSend("1 KiB value sent in place"),
    IndexedCopy("1200 B copy of a buffer with neither address nor array"),
    FrameEcho("12 B frame echo, send(value, codec) and receive(codec)"),
    FrameEchoesPipelined("32 12 B frame echoes pipelined (one op is all 32)"),
}

/** What a platform counts of an operation's allocation, against the pins it was measured to. */
internal interface AllocationGate {
    /** Warms up, counts [rig] in rounds, reports the counts and the time per operation, and fails past a pin. */
    suspend fun check(
        gate: CoreGate,
        rig: Rig,
    )
}

/** [size] bytes counting up, ready to read; a pool's buffer may be larger than asked, so its limit is what is sent. */
private fun payloadOf(size: Int): PlatformBuffer =
    BufferPool.io.allocate(size.bytes).apply {
        repeat(size) { writeByte(it.toByte()) }
        resetForRead()
    }

/** Writes [payload] on [stream] and reads it back, releasing each result buffer. */
private suspend fun roundTrip(
    stream: QuicByteStream,
    payload: PlatformBuffer,
) {
    payload.position(0)
    stream.writeAvailable(payload, 10.seconds)
    var received = 0
    while (received < payload.limit()) {
        val result = stream.read(10.seconds)
        val resultBytes = result.bufferOrNull() ?: fail("the echo ended early: $result")
        received += resultBytes.remaining()
        resultBytes.freeIfNeeded()
    }
}

/** Sends [payload] on [send] and reads its echo on [receive], in place. */
private suspend fun publicRoundTrip(
    send: QuicSendStream,
    receive: QuicReceiveStream,
    payload: PlatformBuffer,
) {
    payload.position(0)
    send.write(payload).orReturn { fail("not sent: $it") }
    var received = 0
    while (received < payload.limit()) {
        received += receive.read { remaining.also { skip() } }.getOrElse { fail("the echo ended early: $it") }
    }
}

/** Sends [source]'s bytes on [stream] as one value, encoded in place into its send queue. */
private suspend fun valueSend(
    stream: QuicStream,
    source: PlatformBuffer,
) {
    stream.send.write(source, WholeBuffer).orReturn { fail("not sent: $it") }
}

/** A buffer's bytes from zero to its limit, its size stated. */
private object WholeBuffer : Encoder<ReadBuffer> {
    override fun encode(
        buffer: WriteBuffer,
        value: ReadBuffer,
        context: EncodeContext,
    ) {
        // The gate's own buffer, one thread: put back to zero, so the encoder leaves the value as it found it.
        value.position(0)
        buffer.write(value)
        value.position(0)
    }

    override fun wireSize(
        value: ReadBuffer,
        context: EncodeContext,
    ): WireSize = WireSize.exact(value.limit().bytes)
}

private suspend fun datagramRoundTrip(
    channel: CoreDatagramChannel,
    payload: PlatformBuffer,
) {
    payload.position(0)
    channel.send(payload)
    when (val result = channel.receive { datagram -> datagram.unguarded().remaining() }) {
        is DatagramReceipt.Received -> Unit
        is DatagramReceipt.Closed -> fail("the echo ended early: ${result.end}")
    }
}

/** Sends [batch] values on [send], then receives their [batch] echoes on [receive], each checked. */
private suspend fun frameEcho(
    send: QuicSendStream,
    receive: QuicReceiveStream,
    batch: Int,
) {
    for (i in 0 until batch) send.queue(Tick(i.toLong()), TickCodec).orReturn { fail("not sent: $it") }
    for (i in 0 until batch) {
        if (receive.read(TickCodec, FRAME_BOUND.bytes) { tick: Tick -> tick }.getOrElse { fail("no echo: $it") }.n !=
            i.toLong()
        ) {
            fail("echo $i")
        }
    }
}

/** The most a frame may be: far above the 12 B a [Tick] takes. */
private const val FRAME_BOUND = 4_096

/** A message of one 8-byte field: the least a value can force on a codec. */
private class Tick(
    val n: Long,
)

/** A 4-byte count of the bytes after it, then the field. */
private object TickCodec : Codec<Tick>, FrameDetector {
    private const val HEADER = 4

    override val wireSize: WireSize = WireSize.atLeast(ByteCount.ZERO)

    override fun encode(
        buffer: WriteBuffer,
        value: Tick,
        context: EncodeContext,
    ) {
        buffer.writeInt(Long.SIZE_BYTES)
        buffer.writeLong(value.n)
    }

    override fun wireSize(
        value: Tick,
        context: EncodeContext,
    ): WireSize = WireSize.exact((HEADER + Long.SIZE_BYTES).bytes)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Tick {
        buffer.readInt()
        return Tick(buffer.readLong())
    }

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize =
        if (stream.available() <
            baseOffset + HEADER
        ) {
            FrameSize.NeedsMoreData
        } else {
            FrameSize.declared(0, (HEADER + stream.peekInt(baseOffset)).toLong())
        }
}
