@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.socket.epoll

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.socket.mapErrnoToException
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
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
import kotlinx.cinterop.usePinned
import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.MSG_DONTWAIT
import platform.posix.MSG_NOSIGNAL
import platform.posix.errno
import platform.posix.iovec
import platform.posix.msghdr
import platform.posix.send
import platform.posix.sendmsg

/** A reset peer is an error, never a SIGPIPE. */
private const val SEND_FLAGS = MSG_DONTWAIT or MSG_NOSIGNAL

/**
 * One non-blocking send of the first [count] of [sources] on [fd], in order, from the memory they are in: bytes the
 * socket took (0 when it takes none now), past which the sources' positions are moved, as NIO's are. A failure is typed.
 */
internal fun sendGather(
    fd: Int,
    sources: Array<ReadBuffer?>,
    count: Int,
): Long {
    val sent = if (count == 1) sendLone(fd, sources[0]!!) else sendVectors(fd, sources, count)
    if (sent == NOT_NOW) return 0
    if (sent < 0) throw mapErrnoToException((-sent).toInt(), "sendmsg")
    var left = sent
    var i = 0
    while (left > 0) {
        val source = sources[i++]!!
        val step = minOf(left, source.remaining().toLong()).toInt()
        source.position(source.position() + step)
        left -= step
    }
    return sent
}

private fun sendLone(
    fd: Int,
    source: ReadBuffer,
): Long {
    val native = source.nativeMemoryAccess
    val managed = source.managedMemoryAccess
    return when {
        native != null -> sendBytes(fd, (native.nativeAddress + source.position()).toCPointer()!!, source.remaining())
        managed != null ->
            managed.backingArray.usePinned { sendBytes(fd, it.addressOf(managed.arrayOffset + source.position()), source.remaining()) }
        else -> sendVectors(fd, arrayOf(source), 1)
    }
}

private fun sendBytes(
    fd: Int,
    from: CPointer<ByteVar>,
    length: Int,
): Long = retried { send(fd, from, length.convert(), SEND_FLAGS) }

/** What [call] answered, or the errno it failed with, negated. */
private inline fun retried(call: () -> Long): Long {
    while (true) {
        val n = call()
        if (n >= 0) return n
        val failure = errno
        if (failure != EINTR) return -failure.toLong()
    }
}

private const val NOT_NOW = -EAGAIN.toLong()

private fun sendVectors(
    fd: Int,
    sources: Array<out ReadBuffer?>,
    count: Int,
): Long =
    memScoped {
        val vectors = allocArray<iovec>(count)
        val held = Held()
        try {
            for (i in 0 until count) {
                val source = sources[i]!!
                vectors[i].iov_base = held.addressOf(source)
                vectors[i].iov_len = source.remaining().convert()
            }
            val message = alloc<msghdr>()
            message.msg_name = null
            message.msg_namelen = 0u
            message.msg_control = null
            message.msg_controllen = 0u
            message.msg_iov = vectors
            message.msg_iovlen = count.convert()
            retried { sendmsg(fd, message.ptr, SEND_FLAGS) }
        } finally {
            held.letGo()
        }
    }

/** What one gather keeps where it is until its system call returned: the arrays pinned and the copies made for it. */
private class Held {
    private val pinned = ArrayList<Pinned<ByteArray>>(0)
    private val copies = ArrayList<PlatformBuffer>(0)

    fun addressOf(source: ReadBuffer): CPointer<ByteVar> {
        val native = source.nativeMemoryAccess
        if (native != null) return (native.nativeAddress + source.position()).toCPointer()!!
        val managed = source.managedMemoryAccess
        if (managed != null) {
            val pin = managed.backingArray.pin()
            pinned.add(pin)
            return pin.addressOf(managed.arrayOffset + source.position())
        }
        // Neither (a slice or composite buffer): copied, read by index.
        val length = source.remaining()
        val copy = BufferFactory.deterministic().allocate(length)
        copies.add(copy)
        val address = copy.nativeMemoryAccess!!.nativeAddress
        val start = source.position()
        for (k in 0 until length) UnsafeMemory.putByte(address + k, source[start + k])
        return address.toCPointer()!!
    }

    fun letGo() {
        for (pin in pinned) pin.unpin()
        for (copy in copies) copy.freeNativeMemory()
    }
}
