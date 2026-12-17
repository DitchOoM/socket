@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.tcp.internal.nio.jvmBytes
import com.ditchoom.tcp.internal.nio.util.blockingClose
import com.ditchoom.tcp.wrapJvmException
import com.ditchoom.transport.SocketClosedException
import java.io.IOException
import java.net.SocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel

/**
 * [SeatChannel] on a non-blocking NIO [channel]: one `read` into the buffer's [ByteBuffer], one `write` for a lone buffer
 * and `writev` for several. The scratch array of the gather's [ByteBuffer]s belongs to the gather's one owner at a time,
 * like the gather, and holds nothing between writes.
 */
internal class NioSeatChannel(
    val channel: SocketChannel,
) : SeatChannel {
    override val socket = SocketRef(channel)

    private var gathered = arrayOfNulls<ByteBuffer>(INITIAL_SOURCES)

    override fun read(into: PlatformBuffer): Int =
        try {
            channel.read(into.jvmBytes)
        } catch (e: IOException) {
            throw wrapJvmException(e)
        }

    override fun write(
        sources: Array<ReadBuffer?>,
        count: Int,
    ): Long =
        try {
            if (count == 1) {
                channel.write(bytesOf(sources[0]!!)).toLong()
            } else {
                if (gathered.size < count) gathered = arrayOfNulls(maxOf(count, gathered.size * 2))
                for (i in 0 until count) gathered[i] = bytesOf(sources[i]!!)
                try {
                    channel.write(gathered, 0, count)
                } finally {
                    for (i in 0 until count) gathered[i] = null
                }
            }
        } catch (e: IOException) {
            throw wrapJvmException(e)
        }

    private fun bytesOf(buffer: ReadBuffer): ByteBuffer = (buffer.unwrapFully() as BaseJvmBuffer).byteBuffer

    override fun finishConnect(): Boolean =
        try {
            channel.finishConnect()
        } catch (e: IOException) {
            throw wrapJvmException(e)
        }

    override fun endOutput() {
        try {
            channel.shutdownOutput()
        } catch (_: Exception) {
            // Already closed, or the peer is gone: no FIN to send.
        }
    }

    override fun discard(): Int =
        try {
            val drop = drops.get()
            drop.clear()
            channel.read(drop)
        } catch (e: IOException) {
            throw wrapJvmException(e)
        }

    override fun closeNow() = channel.blockingClose()

    override fun abortNow() {
        try {
            // A close with a zero linger resets the connection instead of ending it.
            channel.setOption(StandardSocketOptions.SO_LINGER, 0)
        } catch (_: Exception) {
            // Already closed: nothing left to reset.
        }
        // Not blockingClose: it shuts the output down first, which puts a FIN ahead of the reset.
        try {
            channel.close()
        } catch (_: Exception) {
            // Closing again is allowed to throw on some platforms; the channel is closed either way.
        }
    }

    override fun failureOf(failure: Exception): Throwable =
        if (failure is IOException) wrapJvmException(failure) else SocketClosedException.General("Socket failed on its loop", failure)

    private companion object {
        const val INITIAL_SOURCES = 16

        /** What [discard] reads into: one buffer for each loop thread (the only threads that discard), never one for each connection. */
        val drops: ThreadLocal<ByteBuffer> = ThreadLocal.withInitial { ByteBuffer.allocateDirect(16 * 1024) }
    }
}

/** A seat over a NIO [channel]. */
internal fun TcpSeat(
    channel: SocketChannel,
    loop: ChannelLoop,
    chunks: ChunkSource,
): TcpSeat = TcpSeat(NioSeatChannel(channel), loop, chunks)

/** The NIO channel the seat runs on. */
internal val TcpSeat.nio: SocketChannel get() = (channel as NioSeatChannel).channel

/** Connects to [address]; a connect the kernel cannot finish at once waits for the loop. */
internal suspend fun TcpSeat.connect(address: SocketAddress) = connect { nio.connect(address) }
