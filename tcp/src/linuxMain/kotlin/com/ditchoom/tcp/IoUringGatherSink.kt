package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.chunk.CancelledCaller
import com.ditchoom.io.chunk.GatherSink
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.io.loop.uring.Expiry
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.endedByACancel
import com.ditchoom.io.loop.uring.linux.io_uring_prep_sendmsg
import com.ditchoom.io.loop.uring.linux.iovec
import com.ditchoom.io.loop.uring.linux.msghdr
import com.ditchoom.io.loop.uring.unboundedResult
import com.ditchoom.tcp.internal.seat.StreamEnds
import com.ditchoom.tcp.linux.*
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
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
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import platform.posix.EINTR
import platform.posix.MSG_DONTWAIT
import platform.posix.MSG_NOSIGNAL
import platform.posix.errno
import platform.posix.pthread_self
import platform.posix.pthread_t

/** Gathers one caller sends before the ring takes the rest: it never writes for others without bound. */
internal const val INLINE_GATHERS = 16

/**
 * A [PackingWriter]'s gathers through io_uring: ONE `sendmsg` naming every write's bytes in place (zero-copy for
 * native and managed buffers). The kernel may take fewer bytes than named; the writer sends the rest next. Positions
 * are not moved here: the caller moves its own on success.
 *
 * A gather first tries the socket directly ([gather]); one the socket will not take now runs as a coroutine started
 * on the calling thread and resumed on [Dispatchers.Default], never on the poller. A caller cancelled with its
 * bytes in flight leaves only once the kernel is done with its memory ([cancelledCaller]): the send is asked to end
 * ([abandoned]), and its completion tells what went. The owner then copies the unsent rest of a started message (memory from
 * [copies]), the caller leaves at once and the message finishes from the copy; a write with no byte out is taken back whole;
 * an expired deadline with part out ends the link ([closeLink]). A write still queued behind the gather is taken back whole.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IoUringGatherSink(
    private val descriptor: SocketDescriptor,
    /** How a gather the socket would not take now is sent: through the ring (the only production choice). */
    private val ringSend: RingSend = RingSend.Ring,
    /** The memory a cancelled write's unsent rest is copied into: the connection's injected factory. */
    override val copies: BufferFactory = BufferFactory.managed(),
    /** Told by the connection when it ended its own direction: a send after it is a write after our FIN, not a reset. */
    private val ourDirection: OurDirection = OurDirection(),
    /**
     * Told of every send and how it returned. A send that failed leaves the descriptor open: what arrived before the connection
     * ended is still there to read, and then its end, which the socket may have told this send alone.
     */
    private val ends: StreamEnds = StreamEnds(),
    /** Ends the connection when a write is given up with part of it out. */
    private val closeLink: () -> Unit,
) : GatherSink {
    lateinit var writer: PackingWriter

    /** Whether a caller gave up on a write in flight: read on the ring's thread when an operation is prepared. */
    private val callerGaveUp: () -> Boolean = { writer.abandonedPending }

    /**
     * The queue's new owner sends at once: non-blocking `send`/`sendmsg` on this thread, and, while each gather empties,
     * the writes that queued meanwhile, for at most [INLINE_GATHERS] gathers. Only a full send buffer (EAGAIN or a
     * short send), or that budget, hands the staged gather to io_uring ([ringGather]); a lone write costs one system
     * call and no coroutine. The descriptor is held ([SocketDescriptor.withOpenNow]) across each system call.
     */
    override fun gather(
        first: PendingWrite,
        count: Int,
    ) {
        val next =
            try {
                descriptor.withOpenNow { fd -> sendInline(fd) }
            } catch (e: Throwable) {
                // Closed before the first send: the owner fails what it holds and owes.
                writer.gatherFailed(e)
                return
            }
        if (next == Inline.NeedsRing) ringGather(writer.stagedFirst, writer.stagedCount)
    }

    private enum class Inline {
        /** The queue went idle or the gather failed: the next write owns the writer, touch nothing. */
        Done,

        /** The staged gather still owes bytes the socket would not take now: wait for it through io_uring. */
        NeedsRing,
    }

    private fun sendInline(fd: Int): Inline {
        var left = INLINE_GATHERS
        while (left-- > 0) {
            val first = writer.stagedFirst
            val count = writer.stagedCount
            val asked = unsentOf(first, count)
            writer.tally.osCall(count, asked)
            ends.writeBegins()
            val sent = sendNow(fd, first, count)
            if (sent < 0) {
                when (val answer = StreamAnswer.of(-sent)) {
                    is StreamAnswer.Ended -> sendEnded(answer)
                    is StreamAnswer.Again -> {
                        ends.writeReturned()
                        return Inline.NeedsRing
                    }
                }
                return Inline.Done
            }
            ends.writeReturned()
            if (sent > 0) room.moved()
            if (!writer.advance(sent.toLong())) return Inline.Done
            // A short send means the send buffer is full: the rest waits for writability, not for another syscall.
            if (sent < asked || sent == 0) return Inline.NeedsRing
        }
        return Inline.NeedsRing
    }

    private fun unsentOf(
        first: PendingWrite,
        count: Int,
    ): Long {
        var w = first
        var total = 0L
        for (i in 0 until count) {
            total += w.unsent
            if (i + 1 < count) w = w.nextInBatch!!
        }
        return total
    }

    /** Bytes sent, or `-errno` (EAGAIN when the socket takes nothing now). EINTR is retried. */
    private fun sendNow(
        fd: Int,
        first: PendingWrite,
        count: Int,
    ): Int {
        if (count == 1) {
            val b = first.buffer
            val length = first.unsent
            val native = b.nativeMemoryAccess
            val managed = b.managedMemoryAccess
            if (native != null) {
                return sendLoneNow(fd, (native.nativeAddress + first.unsentFrom).toCPointer<ByteVar>()!!, length)
            }
            if (managed != null) {
                return managed.backingArray.usePinned {
                    sendLoneNow(fd, it.addressOf(managed.arrayOffset + first.unsentFrom), length)
                }
            }
        }
        return withVectors(first, count) { message -> sendmsgNow(fd, message.ptr) }
    }

    private fun sendmsgNow(
        fd: Int,
        message: CPointer<msghdr>,
    ): Int {
        while (true) {
            val n = platform.posix.sendmsg(fd, message.reinterpret(), SEND_FLAGS).toInt()
            if (n >= 0) return n
            val e = errno
            if (e != EINTR) return -e
        }
    }

    private fun sendLoneNow(
        fd: Int,
        base: CPointer<ByteVar>,
        length: Int,
    ): Int {
        while (true) {
            val n = platform.posix.send(fd, base, length.convert(), SEND_FLAGS).toInt()
            if (n >= 0) return n
            val e = errno
            if (e != EINTR) return -e
        }
    }

    /** A gather that waits for the socket: one coroutine, `sendmsg` through io_uring, resumed on [Dispatchers.Default]. */
    private fun ringGather(
        first: PendingWrite,
        count: Int,
    ) {
        gathers.launch(start = CoroutineStart.UNDISPATCHED) {
            val caller = pthread_self()
            writer.tally.osCall(count, unsentOf(first, count))
            ends.writeBegins()
            val sent =
                try {
                    descriptor.withOpen { fd -> ringSend.send(descriptor, fd, first, count, callerGaveUp) }
                } catch (e: Throwable) {
                    // Closed by this side, before or while it was parked: nothing was heard of the peer.
                    ends.writeReturned()
                    writer.gatherFailed(e)
                    return@launch
                }
            // A send the kernel was asked to cancel for a caller that gave up: it left nothing of the message out that this
            // operation carried, so the owner settles the write (withdrawn whole, or finished from a copy) and goes on.
            // The cancel may name an earlier send of the same write and find this one in its place: nothing went then either, and the
            // rest is sent again. Only a close ends it, and a closed descriptor refuses the next send.
            val result = if (endedByACancel(sent) && descriptor.isOpen) 0 else sent
            if (result < 0) {
                when (val answer = StreamAnswer.of(-result)) {
                    is StreamAnswer.Ended -> sendEnded(answer)
                    is StreamAnswer.Again -> sendAgain(answer, caller)
                }
                return@launch
            }
            ends.writeReturned()
            if (result > 0) room.moved()
            // The ring may have completed before this coroutine awaited it, so it never suspended and is still on the calling
            // thread: gatherDone would then write the rest of the queue there, past the caller's budget. Leave the thread first.
            if (pthread_self() == caller) yield()
            writer.gatherDone(result.toLong())
        }
    }

    /** The send said how the connection stands: every write held or owed fails with it. */
    private fun sendEnded(answer: StreamAnswer.Ended) {
        val failure = ourDirection.sendFailure(answer, "sendmsg")
        ends.writeFailed(failure)
        writer.gatherFailed(failure)
    }

    /**
     * Nothing went, and the connection stands: waits for room on the ring, in the write lane, and gives the gather back with no byte written,
     * so its owner settles a write whose caller gave up meanwhile and sends the rest from the exact byte.
     */
    private suspend fun sendAgain(
        answer: StreamAnswer.Again,
        caller: pthread_t,
    ) {
        ends.writeReturned()
        try {
            descriptor.withOpen { fd -> room.awaitAfter(answer, descriptor, fd, callerGaveUp) }
        } catch (e: Throwable) {
            // Closed by this side, before or while it waited.
            writer.gatherFailed(e)
            return
        }
        // As after a send that never suspended: the queue is not written on the caller's thread.
        if (pthread_self() == caller) yield()
        writer.gatherDone(0)
    }

    private val room = SendRoom()

    override fun takenCancelled() = closeLink()

    /**
     * A caller gave up on a write the gather holds. The ring's `sendmsg` may be parked, the kernel holding views of the caller's
     * memory, so it is asked to end (`IORING_OP_ASYNC_CANCEL`); its completion says nothing more went. The owner then settles the
     * write in [PackingWriter.advance]: whole withdrawn when no byte of it left, else finished from a copy of the unsent rest, and
     * the caller leaves at once; an expired deadline with part out still ends the link. A peer that never reads holds only the
     * background finish, which the link's own close ends. Raised before asking, so an operation prepared meanwhile sees it.
     */
    override fun abandoned(expired: Boolean) {
        IoUringManager.cancelOperation(descriptor.inFlight(SocketDescriptor.Lane.Write))
    }

    /** The ring's `sendmsg` and the inline `send` read the caller's memory in place: the caller leaves when they are over. */
    override val cancelledCaller: CancelledCaller get() = CancelledCaller.WaitsForTheGather

    private companion object {
        const val SEND_FLAGS = MSG_NOSIGNAL or MSG_DONTWAIT

        /** Gathers belong to no caller: a cancelled caller must not cancel the gather that carries others' bytes. */
        val gathers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}

/** Sends the first [count] writes from [first] as one `sendmsg` and returns the bytes sent or `-errno`: through the ring, or what a test names. */
internal fun interface RingSend {
    suspend fun send(
        descriptor: SocketDescriptor,
        fd: Int,
        first: PendingWrite,
        count: Int,
        callerGaveUp: () -> Boolean,
    ): Int

    companion object {
        val Ring = RingSend { descriptor, fd, first, count, callerGaveUp -> sendGathered(descriptor, fd, first, count, callerGaveUp) }
    }
}

@OptIn(ExperimentalForeignApi::class)
private suspend fun sendGathered(
    descriptor: SocketDescriptor,
    fd: Int,
    first: PendingWrite,
    count: Int,
    callerGaveUp: () -> Boolean,
): Int =
    withVectors(first, count) { message ->
        descriptor
            .submit(fd, SocketDescriptor.Lane.Write, Expiry.Never, declined = callerGaveUp) { sqe, open ->
                io_uring_prep_sendmsg(sqe, open, message.ptr, MSG_NOSIGNAL.convert())
            }.unboundedResult()
    }

/** Names the bytes of the [count] writes from [first] in place (pinned or staged for the call) as one `msghdr`. */
@OptIn(ExperimentalForeignApi::class)
internal inline fun <R> withVectors(
    first: PendingWrite,
    count: Int,
    block: (msghdr) -> R,
): R =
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
                            val scratch = BufferFactory.deterministic().allocate(length.bytes)
                            staged[i] = scratch
                            val address = scratch.nativeMemoryAccess!!.nativeAddress
                            val start = w.unsentFrom
                            scratch.set(0, b, start, length)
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
            block(message)
        } finally {
            pinned.forEach { it?.unpin() }
            staged.forEach { it?.freeNativeMemory() }
        }
    }
