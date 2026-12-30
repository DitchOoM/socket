@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class)

package com.ditchoom.benchmark.file

import com.ditchoom.benchmark.file.c.fb_read_nowait
import com.ditchoom.file.Durability
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.linux.IOSQE_ASYNC
import com.ditchoom.io.loop.uring.linux.IOSQE_IO_LINK
import com.ditchoom.io.loop.uring.linux.io_uring
import com.ditchoom.io.loop.uring.linux.io_uring_cqe
import com.ditchoom.io.loop.uring.linux.io_uring_cqe_get_data64
import com.ditchoom.io.loop.uring.linux.io_uring_cqe_seen
import com.ditchoom.io.loop.uring.linux.io_uring_get_sqe
import com.ditchoom.io.loop.uring.linux.io_uring_peek_cqe
import com.ditchoom.io.loop.uring.linux.io_uring_prep_fsync
import com.ditchoom.io.loop.uring.linux.io_uring_prep_read
import com.ditchoom.io.loop.uring.linux.io_uring_prep_write
import com.ditchoom.io.loop.uring.linux.io_uring_prep_writev
import com.ditchoom.io.loop.uring.linux.io_uring_queue_exit
import com.ditchoom.io.loop.uring.linux.io_uring_queue_init
import com.ditchoom.io.loop.uring.linux.io_uring_sqe
import com.ditchoom.io.loop.uring.linux.io_uring_sqe_set_data64
import com.ditchoom.io.loop.uring.linux.io_uring_submit_and_wait
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.posix.EIO
import platform.posix.memset
import platform.posix.pread
import kotlin.coroutines.ContinuationInterceptor

internal actual fun platformContenders(machine: Machine): List<Contender> =
    listOf(
        BareRing,
        LoopRing("ring-hop", machine) { currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher },
        LoopRing("ring-on-loop", machine) { Dispatchers.Unconfined },
        LoopRing("ring-hop-async", machine, sqeFlags = IOSQE_ASYNC) {
            currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
        },
        WideLane(machine),
        BesideASocket(Ours(machine)),
        CachedRead,
    )

internal actual suspend fun alone(
    name: String,
    dir: String,
) {
    check(name.startsWith("ring-delay-")) { "no such measurement: $name" }
    if (name == "ring-delay-large") return ringDelayOfLargeReads(dir)
    ringDelay(dir, name.substringAfterLast('-').toInt())
}

private const val DATASYNC = 1u

/** `fdatasync` or `fsync` of [fd] on a ring. */
private fun syncOn(
    sqe: CPointer<io_uring_sqe>,
    fd: Int,
    durability: Durability,
) = io_uring_prep_fsync(sqe, fd, if (durability == Durability.Ordered) DATASYNC else 0u)

/** What a ring of our own on this thread can do, with no loop around it: a row's log groups are linked write, then sync. */
private object BareRing : Contender {
    override val name = "bare-ring"

    override suspend fun run(
        shape: Shape,
        dir: String,
        times: Times,
    ) = withFiles(shape, dir, times) { fds, places, took ->
        memScoped {
            val ring = alloc<io_uring>()
            check(io_uring_queue_init(256u, ring.ptr, 0u) == 0) { "no ring" }
            val failed = if (shape.isLog) log(ring.ptr, shape, fds[0], took) else positioned(ring.ptr, shape, fds, places, took)
            io_uring_queue_exit(ring.ptr)
            failed
        }
    }

    private fun positioned(
        ring: CPointer<io_uring>,
        shape: Shape,
        fds: CPointer<IntVar>,
        places: CPointer<LongVar>,
        took: CPointer<LongVar>,
    ): Int =
        memScoped {
            val each = shape.ops / shape.files
            val started = LongArray(shape.files)
            val done = IntArray(shape.files)
            val memory = allocArray<ByteVar>(shape.chunk.toLong() * shape.files)
            memset(memory, 7, (shape.chunk.toLong() * shape.files).convert())

            fun next(file: Int) {
                val sqe = io_uring_get_sqe(ring) ?: error("ring full")
                val room = memory + shape.chunk.toLong() * file
                val at = places[done[file]].toULong()
                started[file] = NativeMachine.nowNs()
                if (shape.what == What.Write) {
                    io_uring_prep_write(sqe, fds[file], room, shape.chunk.toUInt(), at)
                } else {
                    io_uring_prep_read(sqe, fds[file], room, shape.chunk.toUInt(), at)
                }
                io_uring_sqe_set_data64(sqe, file.toULong())
            }
            repeat(shape.files) { next(it) }
            val cqe = alloc<CPointerVar<io_uring_cqe>>()
            var ended = 0
            while (ended < shape.ops) {
                io_uring_submit_and_wait(ring, 1u)
                while (ended < shape.ops && io_uring_peek_cqe(ring, cqe.ptr) == 0) {
                    val answer = cqe.value!!
                    val file = io_uring_cqe_get_data64(answer).toInt()
                    if (answer.pointed.res != shape.chunk) return@memScoped if (answer.pointed.res < 0) -answer.pointed.res else EIO
                    io_uring_cqe_seen(ring, answer)
                    took[ended++] = NativeMachine.nowNs() - started[file]
                    if (++done[file] < each) next(file)
                }
            }
            0
        }

    private fun log(
        ring: CPointer<io_uring>,
        shape: Shape,
        fd: Int,
        took: CPointer<LongVar>,
    ): Int =
        memScoped {
            val memory = allocArray<ByteVar>(shape.bytesPerOp)
            memset(memory, 7, shape.bytesPerOp.convert())
            val parts = allocArray<platform.posix.iovec>(shape.group)
            for (i in 0 until shape.group) {
                parts[i].iov_base = memory + (i * shape.chunk).toLong()
                parts[i].iov_len = shape.chunk.convert()
            }
            val syncs = shape.durability != Durability.InSystem
            val cqe = alloc<CPointerVar<io_uring_cqe>>()

            fun entry(
                isLast: Boolean,
                prepare: (CPointer<io_uring_sqe>) -> Unit,
            ) {
                val sqe = io_uring_get_sqe(ring) ?: error("ring full")
                prepare(sqe)
                if (!isLast) sqe.pointed.flags = IOSQE_IO_LINK.convert()
            }
            for (op in 0 until shape.ops) {
                val start = NativeMachine.nowNs()
                val writes = if (shape.what == What.Each) GROUP else 1
                for (i in 0 until writes) {
                    entry(isLast = !syncs && i == writes - 1) { sqe ->
                        if (writes == 1) {
                            io_uring_prep_writev(sqe, fd, parts.reinterpret(), shape.group.toUInt(), 0u)
                        } else {
                            io_uring_prep_write(sqe, fd, parts[i].iov_base, shape.chunk.toUInt(), 0u)
                        }
                    }
                }
                if (syncs) entry(isLast = true) { syncOn(it, fd, shape.durability) }
                var left = writes + if (syncs) 1 else 0
                while (left > 0) {
                    io_uring_submit_and_wait(ring, left.toUInt())
                    while (left > 0 && io_uring_peek_cqe(ring, cqe.ptr) == 0) {
                        val res = cqe.value!!.pointed.res
                        io_uring_cqe_seen(ring, cqe.value)
                        if (res < 0) return@memScoped -res
                        left--
                    }
                }
                took[op] = NativeMachine.nowNs() - start
            }
            0
        }
}

/**
 * The process's own loop ([IoUringManager]), one operation a submission, as a file engine on it would. [caller] is where the answer is
 * waited for: the caller's own thread, as today for TCP, or the loop's (`Unconfined`: what a handler running on the loop would see).
 */
private class LoopRing(
    override val name: String,
    private val machine: Machine,
    /** `IOSQE_ASYNC`: the kernel hands the operation to a thread of its own at once, so the loop's thread never works on it. */
    private val sqeFlags: UInt = 0u,
    private val caller: suspend () -> CoroutineDispatcher,
) : Contender {
    override suspend fun run(
        shape: Shape,
        dir: String,
        times: Times,
    ) {
        val on = caller()
        memScoped {
            val opened = withOpen(shape, dir)
            // Held for the row, so the ring lives through it as it does while a socket is open.
            val seat = IoUringManager.onSocketOpened()
            withContext(on) {
                if (shape.isLog) {
                    log(shape, opened[0], times)
                } else {
                    coroutineScope { for (i in 0 until shape.files) launch { one(shape, opened[i], times) } }
                }
            }
            seat.close()
            for (fd in opened) platform.posix.close(fd)
        }
    }

    private suspend fun one(
        shape: Shape,
        fd: Int,
        times: Times,
    ) = memScoped {
        val memory = allocArray<ByteVar>(shape.chunk)
        memset(memory, 7, shape.chunk.convert())
        repeat(shape.ops / shape.files) {
            val at = shape.placeOf(it).toULong()
            val start = machine.nowNs()
            val got =
                IoUringManager.submitAndWait { sqe, _ ->
                    if (shape.what == What.Write) {
                        io_uring_prep_write(sqe, fd, memory, shape.chunk.toUInt(), at)
                    } else {
                        io_uring_prep_read(sqe, fd, memory, shape.chunk.toUInt(), at)
                    }
                    sqe.pointed.flags = sqeFlags.convert()
                }
            times.add(machine.nowNs() - start)
            check(got == shape.chunk) { "$shape: $got" }
        }
    }

    private suspend fun log(
        shape: Shape,
        fd: Int,
        times: Times,
    ) = memScoped {
        val memory = allocArray<ByteVar>(shape.bytesPerOp)
        memset(memory, 7, shape.bytesPerOp.convert())
        repeat(shape.ops) {
            val start = machine.nowNs()
            // One write of the whole group stands for the gather: the records are one run of memory here.
            val writes = if (shape.what == What.Each) GROUP else 1
            val size = shape.bytesPerOp / writes
            repeat(writes) { i ->
                val wrote =
                    IoUringManager.submitAndWait { sqe, _ ->
                        io_uring_prep_write(sqe, fd, memory + (i * size).toLong(), size.toUInt(), 0u)
                    }
                check(wrote == size) { "$shape: $wrote" }
            }
            if (shape.durability != Durability.InSystem) {
                check(IoUringManager.submitAndWait { sqe, _ -> syncOn(sqe, fd, shape.durability) } == 0)
            }
            times.add(machine.nowNs() - start)
        }
    }
}

/** The plain call on up to 64 threads, as wide as `Dispatchers.IO` is by itself: is it the ring that wins, or only more reads at once? */
private class WideLane(
    private val machine: Machine,
) : Contender {
    override val name = "wide-lane"
    private val lane = Dispatchers.IO.limitedParallelism(64)

    override fun does(shape: Shape): Boolean = shape.what == What.Read || shape.what == What.Random

    override suspend fun run(
        shape: Shape,
        dir: String,
        times: Times,
    ) {
        val opened = withOpen(shape, dir)
        memScoped {
            coroutineScope {
                for (fd in opened) {
                    val memory = allocArray<ByteVar>(shape.chunk)
                    launch {
                        repeat(shape.ops / shape.files) {
                            val start = machine.nowNs()
                            val got = withContext(lane) { pread(fd, memory, shape.chunk.convert(), shape.placeOf(it)) }
                            times.add(machine.nowNs() - start)
                            check(got == shape.chunk.toLong())
                        }
                    }
                }
            }
        }
        for (fd in opened) platform.posix.close(fd)
    }
}

/** This library in a process that has a socket open, and so the ring: reads that miss the page cache go there. */
private class BesideASocket(
    private val ours: Contender,
) : Contender by ours {
    override val name = "ours-beside-socket"

    override suspend fun run(
        shape: Shape,
        dir: String,
        times: Times,
    ) {
        val socket = IoUringManager.onSocketOpened()
        try {
            ours.run(shape, dir, times)
        } finally {
            socket.close()
        }
    }
}

/** `preadv2(RWF_NOWAIT)` from Kotlin on the caller's thread: what a cached read would cost if it never left that thread. */
private object CachedRead : Contender {
    override val name = "nowait-read"

    override fun does(shape: Shape): Boolean = (shape.what == What.Read || shape.what == What.Random) && shape.cache == Cache.Hot

    override suspend fun run(
        shape: Shape,
        dir: String,
        times: Times,
    ) = withFiles(shape, dir, times) { fds, places, took ->
        memScoped {
            val memory = allocArray<ByteVar>(shape.chunk)
            repeat(shape.ops) {
                val start = NativeMachine.nowNs()
                val fd = fds[it % shape.files]
                val at = places[it / shape.files]
                var got = fb_read_nowait(fd, memory, shape.chunk.toLong(), at)
                // A page the system dropped meanwhile: a plain read, as an engine's slow way would do.
                if (got != shape.chunk.toLong()) got = pread(fd, memory, shape.chunk.convert(), at)
                took[it] = NativeMachine.nowNs() - start
                if (got != shape.chunk.toLong()) return@memScoped if (got < 0) (-got).toInt() else EIO
            }
            0
        }
    }
}
