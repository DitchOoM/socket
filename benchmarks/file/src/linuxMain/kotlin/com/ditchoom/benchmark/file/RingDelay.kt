@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class)

package com.ditchoom.benchmark.file

import com.ditchoom.benchmark.file.c.fb_forget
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
import platform.posix.pread

/** How a load of uncached reads reaches the disk. */
private enum class Load { None, WideLane, Ring, RingAsync }

/**
 * Does a disk under load hold up the sockets of the same ring? An operation that does nothing goes to the process's loop and back, over and
 * over, as a socket's would, while [READERS] coroutines read 4 KiB from places the page cache does not have. How long it took:
 * `file-compare.kexe <dir> ring-delay`, where `<dir>` holds the comparison's file `one`.
 */
internal suspend fun ringDelay(dir: String) {
    val wide = Dispatchers.IO.limitedParallelism(64)
    val places = Shape(What.Random, 4096, 1, Cache.Cold, com.ditchoom.file.Durability.None, READERS)
    val seat = IoUringManager.onSocketOpened()
    for (load in Load.entries + Load.entries) {
        val fd = withOpen(places, dir)[0]
        fb_forget(fd, 0, 0)
        val reads = LongArray(READERS)
        val times = Times(ROUND_TRIPS)
        memScoped {
            val memory = allocArray<ByteVar>(4096L * READERS)
            coroutineScope {
                val disk =
                    launch(Dispatchers.Default) {
                        if (load != Load.None) {
                            repeat(READERS) { reader ->
                                launch {
                                    val room: CPointer<ByteVar> = kotlinx.cinterop.interpretCPointer(memory.rawValue + 4096L * reader)!!
                                    var i = reader
                                    while (isActive) {
                                        val at = places.placeOf(i)
                                        i += READERS
                                        val got =
                                            if (load == Load.WideLane) {
                                                withContext(wide) { pread(fd, room, 4096u, at).toInt() }
                                            } else {
                                                IoUringManager.submitAndWait { sqe, _ ->
                                                    io_uring_prep_read(sqe, fd, room, 4096u, at.toULong())
                                                    if (load == Load.RingAsync) sqe.pointed.flags = IOSQE_ASYNC.convert()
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
                    }
                repeat(ROUND_TRIPS) {
                    val start = NativeMachine.nowNs()
                    IoUringManager.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) }
                    times.add(NativeMachine.nowNs() - start)
                }
                disk.cancelAndJoin()
            }
        }
        close(fd)
        println(
            "RING-DELAY $load: p50 ${times.at(0.5) / 1000} us, p99 ${times.at(0.99) / 1000}, p99.9 ${times.at(0.999) / 1000}, most " +
                "${times.at(1.0) / 1000}; ${reads.sum()} reads meanwhile",
        )
    }
    seat.close()
}

private const val READERS = 256
private const val ROUND_TRIPS = 100_000
