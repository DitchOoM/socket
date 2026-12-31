package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.compression.CompressionAlgorithm
import com.ditchoom.buffer.compression.CompressionException
import com.ditchoom.buffer.compression.CompressionLevel
import com.ditchoom.buffer.compression.StreamingCompressor
import com.ditchoom.buffer.compression.StreamingDecompressor
import com.ditchoom.buffer.compression.WindowBits
import com.ditchoom.buffer.compression.create
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess

internal actual val narrowestWindow: Int = 9

context(memory: BufferFactory)
internal actual fun newDeflater(
    level: Int,
    windowBits: Int,
): WsDeflater = ZlibDeflater(level, windowBits, memory)

/** Output chunk size asked of buffer-compression; its chunks are copied into the carrier's bytes at once. */
internal const val CHUNK = 16 * 1024

/**
 * buffer-compression's zlib (Apple and Linux through cinterop, Node through its zlib handle), reused as it is: each
 * output chunk is copied into the carrier's [Growable] inside the callback. Chunks come from the managed factory, never
 * the carrier's: the library allocates some it never hands over, and only the GC can reclaim those; they are allocated per call (a native engine writing straight into the carrier's bytes is left for later).
 */
private class ZlibDeflater(
    level: Int,
    windowBits: Int,
    private val memory: BufferFactory,
) : WsDeflater {
    private val compressor =
        StreamingCompressor.create(
            algorithm = CompressionAlgorithm.Raw,
            level = CompressionLevel.Custom(level),
            bufferFactory = BufferFactory.managed(),
            outputBufferSize = CHUNK.bytes,
            windowBits = WindowBits(windowBits),
        )
    private var target: Growable? = null
    private var overflow = false
    private val sink: (ReadBuffer) -> Unit = { chunk -> copyInto(chunk) }

    private fun copyInto(chunk: ReadBuffer) {
        val out = target ?: return
        if (overflow || !out.ensure(chunk.remaining())) {
            overflow = true
            return
        }
        out.writeView().write(chunk)
        out.wrote()
    }

    override fun deflate(
        input: ReadBuffer,
        out: Growable,
        flush: Boolean,
    ): Boolean {
        target = out
        overflow = false
        try {
            if (input.hasRemaining()) {
                // buffer-compression on Node only accumulates a view of what it is given until the flush, and the carrier
                // reuses its bytes once this returns: a message cut over several calls is copied to be safe from that.
                val given =
                    if (flush) {
                        input
                    } else {
                        val n = input.remaining()
                        memory.allocate(n.bytes).also {
                            it.write(input)
                            it.resetForRead()
                        }
                    }
                compressor.compress(given, sink)
            }
            if (flush) compressor.flush(sink)
        } finally {
            target = null
        }
        return !overflow
    }

    override fun reset() = compressor.reset()

    override fun close() = compressor.close()
}

/**
 * buffer-compression's inflater: Apple and Linux (on Node it aborts the process on corrupt input; see jsMain).
 *
 * Only bad input is answered [WsInflater.CORRUPT]: a [CompressionException] the library raised for data it could read. An input whose
 * memory the library cannot address is our own mistake and throws at once ([IllegalStateException]), as does anything else that is
 * not a [CompressionException]: the lane ends the link with it, and the peer is not told that it sent bad data (1007).
 */
internal class ZlibInflater(
    private val memory: BufferFactory,
) : WsInflater {
    private val decompressor =
        StreamingDecompressor.create(
            algorithm = CompressionAlgorithm.Raw,
            bufferFactory = BufferFactory.managed(),
            outputBufferSize = CHUNK.bytes,
        )
    private var target: Growable? = null
    private var overflow = false
    private val sink: (ReadBuffer) -> Unit = { chunk -> copyInto(chunk) }

    private fun copyInto(chunk: ReadBuffer) {
        val out = target ?: return
        if (overflow || !out.ensure(chunk.remaining())) {
            overflow = true
            return
        }
        out.writeView().write(chunk)
        out.wrote()
    }

    override fun inflate(
        input: ReadBuffer,
        out: Growable,
    ): Int {
        if (!input.hasRemaining()) return WsInflater.INFLATED
        // buffer-compression refuses a buffer that hides its memory with the same exception as bad data: tell them apart before the call.
        check(input.nativeMemoryAccess != null || input.managedMemoryAccess != null) {
            "The inflater was given ${input::class} which hides its memory: a wrapper must be a BufferWrapper or ViewWrapper"
        }
        target = out
        overflow = false
        try {
            decompressor.decompress(input, sink)
            decompressor.flush(sink)
        } catch (_: CompressionException) {
            // What buffer-compression says of data it could read but not inflate.
            return WsInflater.CORRUPT
        } finally {
            target = null
        }
        input.position(input.limit())
        return if (overflow) WsInflater.TOO_BIG else WsInflater.INFLATED
    }

    override fun reset() = decompressor.reset()

    override fun close() = decompressor.close()
}
