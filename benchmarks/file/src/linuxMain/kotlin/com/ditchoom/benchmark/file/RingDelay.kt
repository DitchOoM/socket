@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class)

package com.ditchoom.benchmark.file

import com.ditchoom.benchmark.file.c.fb_block
import com.ditchoom.benchmark.file.c.fb_forget
import com.ditchoom.benchmark.file.c.fb_open_direct
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.linux.IOSQE_ASYNC
import com.ditchoom.io.loop.uring.linux.io_uring_prep_nop
import com.ditchoom.io.loop.uring.linux.io_uring_prep_read
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.posix.close
import platform.posix.free
import platform.posix.pread
import platform.posix.pwrite

/** How a load of uncached reads reaches the disk. */
private enum class Load {
    None,
    WideLane,
    Ring,
    RingAsync,
    RingAndWrites,
    RingAsyncAndWrites,
    ;

    val writes: Boolean get() = this == RingAndWrites || this == RingAsyncAndWrites

    val forced: Boolean get() = this == RingAsync || this == RingAsyncAndWrites

    /** Fewer where the drive is written to all the while. */
    val roundTrips: Int get() = if (writes) 10_000 else 100_000
}

/**
 * Does a disk under load hold up the sockets of the same ring? An operation that does nothing goes to the process's loop and back, over and
 * over, as a socket's would, while [readers] coroutines read 4 KiB from places the page cache does not have. How long it took:
 * `file-compare.kexe <dir> ring-delay-<readers>`, where `<dir>` holds the comparison's file `one`.
 */
internal suspend fun ringDelay(
    dir: String,
    readers: Int,
) {
    val wide = Dispatchers.IO.limitedParallelism(64)
    val places = Shape(What.Random, 4096, 1, Cache.Cold, com.ditchoom.file.Durability.InSystem, readers)
    val seat = IoUringManager.onSocketOpened()
    for (load in Load.entries + Load.entries) {
        val fd = withOpen(places, dir)[0]
        fb_forget(fd, 0, 0)
        val reads = LongArray(readers)
        // O_DIRECT: each write is in the drive's queue until the drive has it.
        val full = fb_open_direct("$dir/written")
        check(full >= 0) { "no O_DIRECT here" }
        val times = Times(load.roundTrips)
        memScoped {
            val memory = allocArray<ByteVar>(4096L * readers)
            coroutineScope {
                val disk =
                    launch(Dispatchers.Default) {
                        if (load != Load.None) {
                            repeat(readers) { reader ->
                                launch {
                                    val room: CPointer<ByteVar> = kotlinx.cinterop.interpretCPointer(memory.rawValue + 4096L * reader)!!
                                    var i = reader
                                    while (isActive) {
                                        val at = places.placeOf(i)
                                        i += readers
                                        val got =
                                            if (load == Load.WideLane) {
                                                withContext(wide) { pread(fd, room, 4096u, at).toInt() }
                                            } else {
                                                IoUringManager.submitAndWait { sqe, _ ->
                                                    io_uring_prep_read(sqe, fd, room, 4096u, at.toULong())
                                                    if (load.forced) sqe.pointed.flags = IOSQE_ASYNC.convert()
                                                }
                                            }
                                        check(got == 4096) { "$load: $got" }
                                        reads[reader]++
                                        // Out of the cache again, so the next read of this place finds nothing there.
                                        fb_forget(fd, at, 4096)
                                    }
                                }
                            }
                        }
                        if (load.writes) {
                            repeat(WRITERS) {
                                launch {
                                    val block = fb_block(WRITE.toLong())
                                    while (isActive) {
                                        withContext(wide) {
                                            check(
                                                pwrite(full, block, WRITE.convert(), it.toLong() * WRITE) == WRITE.toLong(),
                                            )
                                        }
                                    }
                                    free(block)
                                }
                            }
                        }
                    }
                repeat(load.roundTrips) {
                    val start = NativeMachine.nowNs()
                    IoUringManager.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) }
                    times.add(NativeMachine.nowNs() - start)
                }
                disk.cancelAndJoin()
            }
        }
        close(fd)
        close(full)
        println(
            "RING-DELAY $readers readers, $load: p50 ${times.at(
                0.5,
            ) / 1000} us, p99 ${times.at(0.99) / 1000}, p99.9 ${times.at(0.999) / 1000}, most " +
                "${times.at(1.0) / 1000}; ${reads.sum()} reads meanwhile",
        )
    }
    seat.close()
}

/** Writers that keep the drive's queue full of their own, and what each writes at a time, past the page cache. */
private const val WRITERS = 24
private const val WRITE = 1024 * 1024
