package com.ditchoom.socket.nio2

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.socket.io.GatherSink
import com.ditchoom.socket.io.PackingWriter
import com.ditchoom.socket.io.PendingWrite
import com.ditchoom.socket.nio.util.blockingClose
import com.ditchoom.socket.wrapJvmException
import java.nio.ByteBuffer
import java.nio.channels.AsynchronousSocketChannel
import java.nio.channels.CompletionHandler
import java.util.concurrent.TimeUnit

/**
 * A [PackingWriter]'s gathers on an [AsynchronousSocketChannel]: one write for a lone buffer, one gathering write
 * (`writev`) for several. The channel moves each buffer's position, so a write's unsent bytes always start at its
 * position. The two completion handlers are fields, so a gather
 * allocates nothing once [sources] has grown to the largest batch seen.
 *
 * A cancelled caller whose bytes are in flight closes the channel, as a cancelled write always did here: the kernel
 * may still be reading that caller's memory, and only the close ends the write.
 */
internal class Nio2GatherSink(
    private val channel: AsynchronousSocketChannel,
) : GatherSink {
    lateinit var writer: PackingWriter

    private var sources = arrayOfNulls<ByteBuffer>(INITIAL_SOURCES)
    private var inFlight = 0

    private val single =
        object : CompletionHandler<Int, Unit> {
            override fun completed(
                result: Int,
                attachment: Unit,
            ) = done(result.toLong())

            override fun failed(
                exc: Throwable,
                attachment: Unit,
            ) = fail(exc)
        }

    private val gathered =
        object : CompletionHandler<Long, Unit> {
            override fun completed(
                result: Long,
                attachment: Unit,
            ) = done(result)

            override fun failed(
                exc: Throwable,
                attachment: Unit,
            ) = fail(exc)
        }

    override fun gather(
        first: PendingWrite,
        count: Int,
    ) {
        try {
            if (count == 1) {
                inFlight = 0
                channel.write(byteBufferOf(first), Unit, single)
                return
            }
            if (sources.size < count) sources = arrayOfNulls(maxOf(count, sources.size * 2))
            var w: PendingWrite = first
            for (i in 0 until count) {
                sources[i] = byteBufferOf(w)
                if (i + 1 < count) w = w.nextInBatch!!
            }
            inFlight = count
            // A zero timeout arms no timer: the untimed gathering write (the JDK has no untimed overload for it).
            channel.write(sources, 0, count, 0L, TimeUnit.MILLISECONDS, Unit, gathered)
        } catch (e: Throwable) {
            // The channel refused to start the write (closed, or a write already pending after a close raced in).
            fail(e)
        }
    }

    private fun done(written: Long) {
        clearSources()
        writer.gatherDone(written)
    }

    private fun fail(e: Throwable) {
        clearSources()
        writer.gatherFailed(wrapJvmException(e))
    }

    /** The written buffers are the callers' again: hold no reference to them. */
    private fun clearSources() {
        for (i in 0 until inFlight) sources[i] = null
        inFlight = 0
    }

    override fun takenCancelled() = channel.blockingClose()

    private fun byteBufferOf(w: PendingWrite): ByteBuffer = (w.buffer.unwrapFully() as BaseJvmBuffer).byteBuffer

    private companion object {
        const val INITIAL_SOURCES = 16
    }
}
