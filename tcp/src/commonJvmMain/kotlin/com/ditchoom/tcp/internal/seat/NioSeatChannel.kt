@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.interruptPutAside
import com.ditchoom.tcp.NoLimitReason
import com.ditchoom.tcp.WhileDialing
import com.ditchoom.tcp.internal.nio.jvmBytes
import com.ditchoom.tcp.internal.nio.util.blockingClose
import com.ditchoom.tcp.wrapJvmException
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import java.io.IOException
import java.net.SocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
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
            interruptPutAside { channel.read(into.jvmBytes) }
        } catch (e: IOException) {
            throw wrapJvmException(e, WhileDialing.Not(SocketOperation.Read))
        }

    override fun write(
        sources: Array<ReadBuffer?>,
        count: Int,
    ): Long =
        try {
            if (count == 1) {
                interruptPutAside { channel.write(bytesOf(sources[0]!!)) }.toLong()
            } else {
                if (gathered.size < count) gathered = arrayOfNulls(maxOf(count, gathered.size * 2))
                for (i in 0 until count) gathered[i] = bytesOf(sources[i]!!)
                try {
                    interruptPutAside { channel.write(gathered, 0, count) }
                } finally {
                    for (i in 0 until count) gathered[i] = null
                }
            }
        } catch (e: IOException) {
            throw writeFailure(e)
        }

    /**
     * What a write that threw [e] means: on a channel still open whose output we shut down ourselves it is the write after our
     * FIN (`closeWrite`), which is [ClosedFault.WriteFinished], not a lost connection.
     */
    private fun writeFailure(e: IOException): Throwable =
        if (e is ClosedChannelException && channel.isOpen && channel.socket().isOutputShutdown) {
            TransportException(ClosedFault.WriteFinished, e)
        } else {
            wrapJvmException(e, WhileDialing.Not(SocketOperation.Write))
        }

    /** The limits [writeCapped] restores, by buffer: one array for the channel, owned by the gather's one owner at a time. */
    private var limits = IntArray(INITIAL_SOURCES)

    override fun writeCapped(
        sources: Array<ReadBuffer?>,
        count: Int,
        max: Long,
    ): Long {
        if (limits.size < count) limits = IntArray(maxOf(count, limits.size * 2))
        if (gathered.size < count) gathered = arrayOfNulls(maxOf(count, gathered.size * 2))
        var left = max
        var used = 0
        try {
            // Each buffer is shortened to what is left of [max], and the ones past it are not offered: the kernel takes at most [max].
            while (used < count && left > 0) {
                val bytes = bytesOf(sources[used]!!)
                limits[used] = bytes.limit()
                gathered[used] = bytes
                val take = minOf(left, bytes.remaining().toLong())
                bytes.limit(bytes.position() + take.toInt())
                left -= take
                used++
            }
            return if (used == 0) 0L else interruptPutAside { channel.write(gathered, 0, used) }
        } catch (e: IOException) {
            throw writeFailure(e)
        } finally {
            for (i in 0 until used) {
                gathered[i]!!.limit(limits[i])
                gathered[i] = null
            }
        }
    }

    private fun bytesOf(buffer: ReadBuffer): ByteBuffer = (buffer.unwrapFully() as BaseJvmBuffer).byteBuffer

    /** The one call that needs no [interruptPutAside]: the loop makes it on its own thread, which carries no caller's interrupt. */
    override fun finishConnect(dialing: WhileDialing): Boolean =
        try {
            channel.finishConnect()
        } catch (e: IOException) {
            throw wrapJvmException(e, dialing)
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
            interruptPutAside { channel.read(drop) }
        } catch (e: IOException) {
            throw wrapJvmException(e, WhileDialing.Not(SocketOperation.Read))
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
        if (failure is IOException) {
            wrapJvmException(
                failure,
                WhileDialing.Not(SocketOperation.Read),
            )
        } else {
            TransportException(ClosedFault.LoopStopped, failure)
        }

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
    limit: UnsentLimit = UnsentLimit.PlatformKept(NoLimitReason.UnsupportedHost("unspecified")),
    copies: BufferFactory = BufferFactory.managed(),
    chunks: ChunkSource,
): TcpSeat = TcpSeat(NioSeatChannel(channel), loop, chunks, limit, copies)

/** The NIO channel the seat runs on. */
internal val TcpSeat.nio: SocketChannel get() = (channel as NioSeatChannel).channel

/**
 * Connects to [address]; a connect the kernel cannot finish at once waits for the loop. A socket that came out connected to itself (on
 * Linux a client whose ephemeral port equals the port it dialed on its own machine, with nothing listening, connects to itself by TCP
 * simultaneous open) is closed by the caller as a refusal: nothing is on the other end, and it would read back what it writes.
 */
internal suspend fun TcpSeat.connect(
    address: SocketAddress,
    dialing: WhileDialing,
) {
    connect(dialing) {
        try {
            interruptPutAside { nio.connect(address) }
        } catch (e: IOException) {
            throw wrapJvmException(e, dialing)
        }
    }
    if (dialing is WhileDialing.To && nio.localAddress == nio.remoteAddress) {
        throw TransportException(TransportFailure.Connect.Refused(dialing.dialed, PlatformDetail.Text("connected to itself")))
    }
}
