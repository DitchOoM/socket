@file:OptIn(InternalIoApi::class, InternalBufferApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.buffer.pool.segmentsRunSlice
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.buffer.writeText
import com.ditchoom.io.InternalIoApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A received piece holds its chunk; a slice of the piece is a view of what the piece holds and takes no share of the chunk's run for
 * itself. So the run is back in its pool when the piece is, however often it was sliced, shared or kept by a reader on the way.
 */
class KeptPieceSlicesTests {
    private val runs =
        BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 8, defaultBufferSize = 1024.bytes, factory = BufferFactory.Default)

    private fun out(): Long = runs.stats().let { it.poolMisses - it.currentPoolSize }

    /** Runs [with] on a received piece of "abcdef", then ends its link. */
    private fun piece(with: (com.ditchoom.buffer.pool.ByteSegments) -> Unit) {
        val chunks = ReceiveChunkPool(1024, 2, FactoryChunkMemory(runs)) { }
        val chunk = chunks.acquire({ it }, { null }, { null })!!
        chunk.buffer.writeText("abcdef")
        val piece = chunk.keep(0, 6)
        chunk.release()
        with(piece)
        chunks.close()
    }

    @Test
    fun aReaderThatKeepsAPieceGivesItsRunBack() {
        piece { piece ->
            val kept = segmentsRunSlice(handleOf(piece), 0, 1, 4)
            piece.close()
            assertEquals("bcde", kept.readText(4))
            kept.freeIfNeeded()
        }
        assertEquals(0L, out())
    }

    @Test
    fun aPieceTwoOwnersReadGivesItsRunBack() {
        piece { piece ->
            val second = piece.share()
            second.forEachRun { assertEquals("abcdef", it.readText(6)) }
            piece.close()
            second.close()
        }
        assertEquals(0L, out())
    }

    /** Every way to the bytes: a slice has none left once its piece went back, also when the piece's object serves the next one. */
    @Test
    fun aSliceOfAPieceThatWentBackIsRefusedAsAReleasedBufferIs() {
        val chunks = ReceiveChunkPool(1024, 1, FactoryChunkMemory(runs)) { }
        val chunk = chunks.acquire({ it }, { null }, { null })!!
        chunk.buffer.writeText("abcdefghijklmnop")
        val piece = chunk.keep(0, 16)
        val slices = mutableListOf<PlatformBuffer>()
        piece.forEachRun { run ->
            val whole = run.slice() as PlatformBuffer
            slices += whole
            slices += whole.slice()
            slices += run.slice(1, 9) as PlatformBuffer
        }
        assertEquals("bcdefghi", slices.last().slice(0, 8).readText(8))
        piece.close()
        val next = chunk.keep(0, 16)
        for (slice in slices) {
            for ((way, use) in ways) assertFailsWith<IllegalStateException>(way) { use(slice) }
        }
        next.close()
        chunk.release()
        chunks.close()
        assertEquals(0L, out())
    }

    private val ways: Map<String, (PlatformBuffer) -> Any?> =
        mapOf(
            "readByte" to { it.readByte() },
            "readShort" to { it.readShort() },
            "readInt" to { it.readInt() },
            "readLong" to { it.readLong() },
            "readFloat" to { it.readFloat() },
            "readDouble" to { it.readDouble() },
            "get" to { it[0] },
            "getUnchecked" to { it.getUnchecked(0) },
            "getShort" to { it.getShort(0) },
            "getInt" to { it.getInt(0) },
            "getLong" to { it.getLong(0) },
            "getLongUnchecked" to { it.getLongUnchecked(0) },
            "readByteArray" to { it.readByteArray(1) },
            "readInto" to { it.readInto(ByteArray(1)) },
            "readText" to { it.readText(1) },
            "indexOf" to { it.indexOf(1) },
            "contentEquals" to { it.contentEquals(it) },
            "mismatch" to { it.mismatch(it) },
            "slice" to { it.slice() },
            "a slice of a range" to { it.slice(0, 1) },
            "writeByte" to { it.writeByte(1) },
            "writeInt" to { it.writeInt(1) },
            "writeLong" to { it.writeLong(1) },
            "set" to { it.set(0, 1.toByte()) },
            "write" to { it.write(ReadBuffer.EMPTY_BUFFER) },
            "fill" to { it.fill(1) },
            "xorMask" to { it.xorMask(1) },
            "compact" to { it.compact() },
            "unwrapFully" to { it.unwrapFully() },
            "its address" to { it.nativeMemoryAccess?.nativeAddress ?: it.unwrapFully() },
        )
}
