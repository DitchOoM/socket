@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.flow.ConnectedDatagramChannel
import com.ditchoom.buffer.flow.DatagramReadResult
import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.socket.quic.DatagramSupport
import com.ditchoom.socket.quic.QuicByteStream
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.core.demux.withCoreEchoServer
import com.ditchoom.socket.quic.core.udp.Addressed
import com.ditchoom.socket.quic.core.udp.NativeBytes
import com.ditchoom.socket.quic.core.udp.heapIntoOf
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.quic.read
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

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
            withCoreEchoServer { server ->
                val client = connectCore(server.port, factory = BufferFactory.network())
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
            val on = coreTestOptions.copy(datagrams = DatagramSupport.Enabled())
            withCoreServer(options = on, onConnection = { echoDatagrams(it.datagramChannel()) }) { server ->
                val client = connectCore(server.port, factory = BufferFactory.network(), options = on)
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

    /** A 1 KiB value encoded in place into the stream's send queue: the public path's send of a value. */
    @Test
    fun aValueSendOfOneKib() =
        recordedBlocking {
            withCoreServer(onConnection = { drain(it) }) { server ->
                val client = connectCore(server.port, factory = BufferFactory.network())
                val stream =
                    client.connection
                        .public()
                        .openStream()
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
     * A caller's buffer with neither an address nor an array (a slice behind an interface) is copied into wire memory
     * byte by index: every byte lands at its offset, the byte after is untouched, the caller's position and limit stay.
     */
    @Test
    fun anIndexedCopyLandsEveryByteAndLeavesTheCallersBuffer() {
        val (memory, source) = indexedCopyParts()
        val into = heapIntoOf(memory.owner, memory.address)
        for (length in COPY_LENGTHS) {
            for (i in 0 until COPY_MEMORY step 4) memory.putInt(i, 0)
            NativeBytes.copyBuffer(source, length, memory.address + TO_OFFSET, into)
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
            val into = heapIntoOf(memory.owner, memory.address)
            gate.check(
                CoreGate.IndexedCopy,
                object : Rig(COPIES) {
                    override suspend fun op() = NativeBytes.copyBuffer(source, INDEXED_COPY, memory.address + TO_OFFSET, into)
                },
            )
            assertEquals(FROM, source.position(), "the caller's position")
            memory.free()
        }

    /** Wire memory, and a caller's source that has neither address nor array, positioned at [FROM] of a slice. */
    private fun indexedCopyParts(): Pair<NativeBytes, ReadBuffer> {
        val memory =
            when (val made = NativeBytes.of(BufferFactory.network().allocate(COPY_MEMORY))) {
                is Addressed.Native -> made.bytes
                is Addressed.NotAddressable -> fail("network memory without an address")
            }
        val heap = BufferFactory.managed().allocate(COPY_MEMORY + SLICED)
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
        connection.handleStreams { stream ->
            while (true) {
                when (val read = stream.read(10.seconds)) {
                    is ReadResult.Data -> read.buffer.freeIfNeeded()
                    else -> break
                }
            }
            stream.close()
        }
    }

    private suspend fun echoDatagrams(channel: ConnectedDatagramChannel) {
        while (true) {
            when (val result = channel.receive()) {
                is DatagramReadResult.Received -> {
                    val payload = result.datagram.payload
                    channel.send(payload)
                    payload.freeIfNeeded()
                }
                is DatagramReadResult.Closed -> return
            }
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
        val COPY_LENGTHS = intArrayOf(1, 64, 1_200, 16 * 1024, COPY_MEMORY - SLICE_TAIL - FROM)
    }
}

/** An operation a gate counts, by what it is. */
internal enum class CoreGate(
    val label: String,
) {
    OneStreamEcho("64 B echo on one stream"),
    DatagramEcho("64 B datagram echo"),
    ValueSend("1 KiB value sent in place"),
    IndexedCopy("1200 B copy of a buffer with neither address nor array"),
}

/**
 * [ops] runs of [op] make one round; the platform warms up with rounds of its own first. Each [op] is a tail call or no
 * suspend call at all, so the rig adds no continuation of its own to what is counted (a suspend lambda would add one).
 */
internal abstract class Rig(
    val ops: Int,
) {
    abstract suspend fun op()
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
    BufferFactory.network().allocate(size).apply {
        repeat(size) { writeByte(it.toByte()) }
        resetForRead()
    }

/** Writes [payload] on [stream] and reads it back, releasing each result buffer. */
private suspend fun roundTrip(
    stream: QuicByteStream,
    payload: PlatformBuffer,
) {
    payload.position(0)
    stream.write(payload, 10.seconds)
    var received = 0
    while (received < payload.limit()) {
        val result = stream.read(10.seconds)
        if (result !is ReadResult.Data) fail("the echo ended early: $result")
        received += result.buffer.remaining()
        result.buffer.freeIfNeeded()
    }
}

/** Sends [source]'s bytes on [stream] as one value, encoded in place into its send queue. */
private suspend fun valueSend(
    stream: QuicStream,
    source: PlatformBuffer,
) {
    if (stream.send.send(source, WholeBuffer) !== StreamWrite.Written) fail("not sent")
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
    ): WireSize = WireSize.Exact(value.limit())
}

private suspend fun datagramRoundTrip(
    channel: ConnectedDatagramChannel,
    payload: PlatformBuffer,
) {
    payload.position(0)
    channel.send(payload)
    when (val result = channel.receive()) {
        is DatagramReadResult.Received -> result.datagram.payload.freeIfNeeded()
        is DatagramReadResult.Closed -> fail("the echo ended early: ${result.reason}")
    }
}

/** Rounds' totals as per-operation least, median and most. */
internal class Spread(
    val min: Double,
    val median: Double,
    val max: Double,
) {
    override fun toString() = "${min.oneDecimal()} (median ${median.oneDecimal()}, max ${max.oneDecimal()})"

    companion object {
        fun of(
            totals: List<Long>,
            ops: Int,
        ): Spread {
            val sorted = totals.sorted().map { it.toDouble() / ops }
            return Spread(sorted.first(), sorted[sorted.size / 2], sorted.last())
        }
    }
}

private fun Double.oneDecimal(): String =
    kotlin.math
        .round(this * 10)
        .toLong()
        .let { "${it / 10}.${kotlin.math.abs(it % 10)}" }
