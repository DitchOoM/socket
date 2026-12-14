package com.ditchoom.tcp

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
import com.ditchoom.io.decode.DeclaresDecodeCost
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.io.receive
import com.ditchoom.io.send
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.ServerSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A message: its id and the size of its payload; on the wire a 4-byte total, a 4-byte id, then the payload. */
private class Blob(
    val id: Int,
    val payload: Int,
)

private class BlobCodec(
    override val wireSize: WireSize,
    override val decodeCost: DecodeCost,
    private val decodedOn: (Int, String) -> Unit,
) : Codec<Blob>,
    FrameDetector,
    DeclaresDecodeCost {
    override fun encode(
        buffer: WriteBuffer,
        value: Blob,
        context: EncodeContext,
    ) {
        buffer.writeInt(HEADER + value.payload)
        buffer.writeInt(value.id)
        repeat(value.payload) { buffer.writeByte(0) }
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
        decodedOn(id, Thread.currentThread().name)
        return Blob(id, total - HEADER)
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

/**
 * Where a TCP receive's frame is decoded: a small whole frame on the loop's thread, in the pass that read it, a large one by the
 * reader; the stream's order is the sender's across both.
 */
class TcpFramePlacementTests {
    private fun onLoop(thread: String) = thread.startsWith("io-loop")

    private suspend fun exchange(
        codec: BlobCodec,
        sends: List<Blob>,
    ): List<Int> {
        val server = ServerSocket.allocate()
        val accepted = CompletableDeferred<ClientSocket>()
        val flow = server.bindLoopback()
        val serving = Dispatchers.Default.let { kotlinx.coroutines.CoroutineScope(it).launch { flow.collect { accepted.complete(it) } } }
        val client = ClientSocket.allocate()
        client.open(server.port(), LOOPBACK_V4)
        val served = withTimeout(10.seconds) { accepted.await() }
        try {
            val ids = ArrayList<Int>()
            val reader =
                kotlinx.coroutines.CoroutineScope(Dispatchers.Default).async {
                    repeat(sends.size) {
                        served.receive(codec) { blob: Blob -> ids += blob.id }.orReturn { error("receive failed: $it") }
                    }
                }
            for (blob in sends) {
                client.send(blob, codec).fold({ }, { error("send failed: $it") })
                // The reader parks again before the next frame arrives, so the loop is the thread that reads it.
                delay(100.milliseconds)
            }
            withTimeout(20.seconds) { reader.await() }
            return ids
        } finally {
            client.close()
            served.close()
            server.close()
            serving.cancel()
        }
    }

    @Test
    fun aSmallFrameIsDecodedOnTheLoopALargeOneByTheReaderAndTheOrderIsTheSenders() =
        runBlocking {
            val seen = java.util.concurrent.ConcurrentHashMap<Int, String>()
            val codec = BlobCodec(WireSize.atLeast(8.bytes), DecodeCost.Transform) { id, thread -> seen[id] = thread }
            val ids = exchange(codec, listOf(Blob(1, 56), Blob(2, 64 * 1024), Blob(3, 56), Blob(4, 120)))
            assertEquals(listOf(1, 2, 3, 4), ids)
            assertTrue(onLoop(seen.getValue(1)), "a 64-byte frame was decoded on ${seen[1]}")
            assertTrue(!onLoop(seen.getValue(2)), "a 64 KiB frame of a Transform codec was decoded on ${seen[2]}, the loop")
            assertTrue(onLoop(seen.getValue(3)), "a 64-byte frame after a large one was decoded on ${seen[3]}")
            assertTrue(onLoop(seen.getValue(4)), "a 128-byte frame was decoded on ${seen[4]}")
        }

    @Test
    fun aCodecOfOneSmallExactSizeIsAlwaysDecodedOnTheLoop() =
        runBlocking {
            val seen = java.util.concurrent.ConcurrentHashMap<Int, String>()
            val codec = BlobCodec(WireSize.exact(64.bytes), DecodeCost.Parse) { id, thread -> seen[id] = thread }
            val ids = exchange(codec, (1..5).map { Blob(it, 56) })
            assertEquals((1..5).toList(), ids)
            for (id in ids) assertTrue(onLoop(seen.getValue(id)), "frame $id was decoded on ${seen[id]}")
        }
}
