package com.ditchoom.websocket

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.unwrapFully
import java.nio.ByteBuffer
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

internal actual val narrowestWindow: Int = 15

context(memory: BufferFactory)
internal actual fun newDeflater(
    level: Int,
    windowBits: Int,
): WsDeflater = JvmDeflater(level, memory)

context(memory: BufferFactory)
internal actual fun newInflater(): WsInflater = JvmInflater(memory)

/** Least room asked for before each deflate/inflate call. */
private const val STEP = 8 * 1024

/**
 * The JDK's zlib on ByteBuffers, in and out, with no copy and no allocation per call: the input is the lent bytes'
 * own buffer, the output the carrier's [Growable]. A buffer that is not JVM-backed is staged through one reused direct
 * buffer. ByteBuffer overloads need JDK 11 / Android API 35; older runtimes take the array path through [Staging].
 */
private class JvmDeflater(
    level: Int,
    memory: BufferFactory,
) : WsDeflater {
    private val deflater = Deflater(level, true)
    private val staging = Staging(memory)

    override fun deflate(
        input: ReadBuffer,
        out: Growable,
        flush: Boolean,
    ): Boolean {
        if (input.hasRemaining()) {
            staging.setInput(deflater, input)
            while (!deflater.needsInput()) {
                if (!out.ensure(STEP)) return false
                step(out, Deflater.NO_FLUSH)
            }
            input.position(input.limit())
        }
        if (flush) {
            while (true) {
                if (!out.ensure(STEP)) return false
                val room = out.buffer.capacity - out.writeAt
                if (step(out, Deflater.SYNC_FLUSH) < room) break
            }
        }
        return true
    }

    private fun step(
        out: Growable,
        mode: Int,
    ): Int {
        val view = out.writeView()
        val n = staging.deflateInto(deflater, view, mode)
        view.position(out.writeAt + n)
        out.wrote()
        return n
    }

    override fun reset() = deflater.reset()

    override fun close() {
        deflater.end()
        staging.close()
    }
}

private class JvmInflater(
    memory: BufferFactory,
) : WsInflater {
    private val inflater = Inflater(true)
    private val staging = Staging(memory)

    override fun inflate(
        input: ReadBuffer,
        out: Growable,
    ): Int {
        if (!input.hasRemaining()) return WsInflater.INFLATED
        try {
            staging.setInput(inflater, input)
            while (true) {
                if (inflater.finished()) {
                    // The peer ended the stream (BFINAL): the rest of the message cannot be inflated.
                    return if (inflater.remaining > 0) WsInflater.CORRUPT else WsInflater.INFLATED.also { input.position(input.limit()) }
                }
                if (inflater.needsDictionary()) return WsInflater.CORRUPT
                if (!out.ensure(STEP)) return WsInflater.TOO_BIG
                val view = out.writeView()
                val room = view.capacity - out.writeAt
                val n = staging.inflateInto(inflater, view)
                view.position(out.writeAt + n)
                out.wrote()
                if (n < room && inflater.needsInput()) break
            }
        } catch (_: DataFormatException) {
            return WsInflater.CORRUPT
        }
        input.position(input.limit())
        return WsInflater.INFLATED
    }

    override fun reset() = inflater.reset()

    override fun close() {
        inflater.end()
        staging.close()
    }
}

/** How bytes reach zlib: the buffer's own ByteBuffer when it has one, else a copy into one reused direct buffer. */
private class Staging(
    private val memory: BufferFactory,
) {
    private var direct: PlatformBuffer? = null
    private var byteBuffers = true

    fun setInput(
        deflater: Deflater,
        input: ReadBuffer,
    ) {
        val bb = inputOf(input)
        if (byteBuffers) {
            try {
                deflater.setInput(bb)
                return
            } catch (_: NoSuchMethodError) {
                byteBuffers = false
            }
        }
        deflater.setInput(arrayOf(bb))
    }

    fun setInput(
        inflater: Inflater,
        input: ReadBuffer,
    ) {
        val bb = inputOf(input)
        if (byteBuffers) {
            try {
                inflater.setInput(bb)
                return
            } catch (_: NoSuchMethodError) {
                byteBuffers = false
            }
        }
        inflater.setInput(arrayOf(bb))
    }

    fun deflateInto(
        deflater: Deflater,
        out: PlatformBuffer,
        mode: Int,
    ): Int {
        val own = (out.unwrapFully() as? BaseJvmBuffer)?.byteBuffer
        if (own == null) return viaArray(out) { a -> deflater.deflate(a, 0, a.size, mode) }
        val bb = own
        if (byteBuffers) {
            try {
                val at = bb.position()
                deflater.deflate(bb, mode)
                return bb.position() - at
            } catch (_: NoSuchMethodError) {
                byteBuffers = false
            }
        }
        @Suppress("NoByteArrayInProd") // java.util.zip before JDK 11 / Android 35 takes arrays only
        val tmp = ByteArray(bb.remaining())
        val n = deflater.deflate(tmp, 0, tmp.size, mode)
        bb.put(tmp, 0, n)
        bb.position(bb.position() - n)
        return n
    }

    fun inflateInto(
        inflater: Inflater,
        out: PlatformBuffer,
    ): Int {
        val own = (out.unwrapFully() as? BaseJvmBuffer)?.byteBuffer
        if (own == null) return viaArray(out) { a -> inflater.inflate(a, 0, a.size) }
        val bb = own
        if (byteBuffers) {
            try {
                val at = bb.position()
                inflater.inflate(bb)
                return bb.position() - at
            } catch (_: NoSuchMethodError) {
                byteBuffers = false
            }
        }
        @Suppress("NoByteArrayInProd") // java.util.zip before JDK 11 / Android 35 takes arrays only
        val tmp = ByteArray(bb.remaining())
        val n = inflater.inflate(tmp, 0, tmp.size)
        bb.put(tmp, 0, n)
        bb.position(bb.position() - n)
        return n
    }

    /** Output into a buffer with no ByteBuffer of its own (a caller's factory): through an array, then written back. */
    private inline fun viaArray(
        out: PlatformBuffer,
        produce: (ByteArray) -> Int,
    ): Int {
        @Suppress("NoByteArrayInProd") // java.util.zip writes arrays; this buffer offers no ByteBuffer
        val tmp = ByteArray(out.remaining())
        val n = produce(tmp)
        val at = out.position()
        out.writeBytes(tmp, 0, n)
        out.position(at)
        return n
    }

    /** [input]'s bytes as a ByteBuffer positioned on them; [input]'s own when it is JVM-backed. */
    private fun inputOf(input: ReadBuffer): ByteBuffer {
        val own = input.unwrapFully() as? BaseJvmBuffer
        if (own != null) {
            val bb = own.byteBuffer
            if (bb.position() == input.position() && bb.limit() == input.limit()) return bb
        }
        val n = input.remaining()
        var d = direct
        if (d == null || d.capacity < n) {
            d?.freeNativeMemory()
            d = memory.allocate(maxOf(n, STEP).bytes)
            direct = d
        }
        d.resetForWrite()
        val at = input.position()
        d.write(input)
        input.position(at)
        d.resetForRead()
        (d.unwrapFully() as? BaseJvmBuffer)?.let { return it.byteBuffer }
        // The memory in scope hands out buffers with no ByteBuffer of their own (a counting or strict wrapper): through an array.
        @Suppress("NoByteArrayInProd") // java.util.zip takes a ByteBuffer or an array; this staging has no ByteBuffer
        val copy = ByteArray(n)
        for (i in 0 until n) copy[i] = d[i]
        return ByteBuffer.wrap(copy)
    }

    /** The array path: [bb]'s remaining bytes copied out. */
    @Suppress("NoByteArrayInProd") // java.util.zip before JDK 11 / Android 35 takes arrays only
    private fun arrayOf(bb: ByteBuffer): ByteArray {
        val a = ByteArray(bb.remaining())
        bb.duplicate().get(a)
        bb.position(bb.limit())
        return a
    }

    fun close() {
        direct?.freeNativeMemory()
        direct = null
    }
}
