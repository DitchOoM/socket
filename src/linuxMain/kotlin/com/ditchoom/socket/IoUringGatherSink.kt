package com.ditchoom.socket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.socket.io.GatherSink
import com.ditchoom.socket.io.PackingWriter
import com.ditchoom.socket.io.PendingWrite
import com.ditchoom.socket.linux.*
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.Pinned
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pin
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toCPointer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * A [PackingWriter]'s gathers through io_uring: ONE `sendmsg` naming every write's bytes in place (zero-copy for
 * native and managed buffers). The kernel may take fewer bytes than named; the writer sends the rest next. Positions
 * are not moved here: the caller moves its own on success.
 *
 * Each gather runs as a coroutine started on the calling thread and resumed on [Dispatchers.Default], never on the
 * poller. A cancelled caller whose bytes are in flight closes the socket ([closeLink]): the kernel may still be
 * reading that caller's memory.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IoUringGatherSink(
    private val descriptor: SocketDescriptor,
    private val closeLink: () -> Unit,
) : GatherSink {
    lateinit var writer: PackingWriter

    override fun gather(
        first: PendingWrite,
        count: Int,
    ) {
        gathers.launch(start = CoroutineStart.UNDISPATCHED) {
            val sent =
                try {
                    descriptor.withOpen { fd -> sendGathered(fd, first, count) }
                } catch (e: Throwable) {
                    writer.gatherFailed(e)
                    return@launch
                }
            if (sent < 0) {
                val failure = mapErrnoToException(-sent, "sendmsg")
                if (failure is SocketClosedException) closeLink()
                writer.gatherFailed(failure)
                return@launch
            }
            writer.gatherDone(sent.toLong())
        }
    }

    private suspend fun sendGathered(
        fd: Int,
        first: PendingWrite,
        count: Int,
    ): Int =
        memScoped {
            val vectors = allocArray<iovec>(count)
            val pinned = arrayOfNulls<Pinned<ByteArray>>(count)
            val staged = arrayOfNulls<PlatformBuffer>(count)
            try {
                var w = first
                for (i in 0 until count) {
                    val b = w.buffer
                    val length = w.unsent
                    val native = b.nativeMemoryAccess
                    val managed = b.managedMemoryAccess
                    val base: COpaquePointer =
                        when {
                            native != null -> (native.nativeAddress + w.unsentFrom).toCPointer<ByteVar>()!!
                            managed != null -> {
                                val pin = managed.backingArray.pin()
                                pinned[i] = pin
                                pin.addressOf(managed.arrayOffset + w.unsentFrom)
                            }
                            else -> {
                                // Neither (a slice or composite buffer): stage it, read by index, source unmoved.
                                val scratch = BufferFactory.deterministic().allocate(length)
                                staged[i] = scratch
                                val address = scratch.nativeMemoryAccess!!.nativeAddress
                                val start = w.unsentFrom
                                for (k in 0 until length) UnsafeMemory.putByte(address + k, b[start + k])
                                address.toCPointer<ByteVar>()!!
                            }
                        }
                    vectors[i].iov_base = base
                    vectors[i].iov_len = length.convert()
                    if (i + 1 < count) w = w.nextInBatch!!
                }
                val message = alloc<msghdr>()
                message.msg_iov = vectors
                message.msg_iovlen = count.convert()
                descriptor.submit(fd, SocketDescriptor.Lane.Write, null) { sqe, open ->
                    io_uring_prep_sendmsg(sqe, open, message.ptr, MSG_NOSIGNAL.convert())
                }
            } finally {
                pinned.forEach { it?.unpin() }
                staged.forEach { it?.freeNativeMemory() }
            }
        }

    override fun takenCancelled() = closeLink()

    private companion object {
        /** Gathers belong to no caller: a cancelled caller must not cancel the gather that carries others' bytes. */
        val gathers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
