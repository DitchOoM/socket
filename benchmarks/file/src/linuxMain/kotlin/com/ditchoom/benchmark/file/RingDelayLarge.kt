@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class)

package com.ditchoom.benchmark.file

import com.ditchoom.benchmark.file.c.fb_forget
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.file.Create
import com.ditchoom.file.Durability
import com.ditchoom.file.FilePosition
import com.ditchoom.file.FileSystem
import com.ditchoom.file.System
import com.ditchoom.file.path.FilePath
import com.ditchoom.file.read
import com.ditchoom.file.write
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.linux.io_uring_prep_nop
import com.ditchoom.outcome.Outcome
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import platform.posix.O_RDONLY
import platform.posix.close
import platform.posix.open

private const val MIB = 1024 * 1024

/** What the readers ask `:file` for, over and over, while the sockets' ring is timed. */
private enum class Large(
    val readers: Int,
    val size: Int,
    val isCold: Boolean = false,
) {
    Nothing(0, 0),
    OneOf256MiB(1, 256 * MIB),
    EightOf4MiB(8, 4 * MIB),
    SixtyFourCold1MiB(64, MIB, isCold = true),
    SixtyFourCold64KiB(64, MIB / 16, isCold = true),
}

/**
 * How long do reads of what the page cache holds hold up the sockets? The kernel copies those bytes on the thread that hands it the read. An
 * operation that does nothing goes round the process's ring, as a socket's would, while readers ask `:file`:
 * `file-compare.kexe <dir> ring-delay-large`.
 */
internal suspend fun ringDelayOfLargeReads(dir: String) {
    val path = FilePath.of("$dir/large").fold({ it }, { error("$it") })
    val fs = FileSystem.System
    val piece = BufferFactory.deterministic().allocate((4 * MIB).bytes)
    fs
        .write(path, Create.IfMissing) {
            for (i in 0 until FILE / (4 * MIB)) {
                piece.position(0)
                piece.setLimit(4 * MIB)
                write(FilePosition.endOf((i.toLong() * 4 * MIB).bytes), piece).fold({ }, { error("$it") })
            }
            // What the drive does not have yet cannot be put out of the cache.
            sync(Durability.Flushed)
        }.fold({ }, { error("$it") })
    piece.freeIfNeeded()
    val hint = open(path.text, O_RDONLY)
    val seat = IoUringManager.onSocketOpened()
    for (load in Large.entries + Large.entries) {
        val times = Times(MOST_TRIPS)
        val read = LongArray(maxOf(load.readers, 1))
        val began = NativeMachine.nowNs()
        fs
            .read(path) {
                coroutineScope {
                    val readers =
                        launch(Dispatchers.Default) {
                            repeat(load.readers) { reader ->
                                launch {
                                    val room = BufferFactory.deterministic().allocate(load.size.bytes)
                                    val at = reader.toLong() * load.size
                                    while (isActive) {
                                        // All of it: the cache holds pages of several MiB, and one that is forgotten in part stays.
                                        if (load.isCold) fb_forget(hint, 0, 0)
                                        room.position(0)
                                        room.setLimit(load.size)
                                        read[reader] +=
                                            read(FilePosition.endOf(at.bytes), room).fold({ it.count }, { error("$it") }).toLong()
                                    }
                                    room.freeIfNeeded()
                                }
                            }
                        }
                    var trips = 0
                    while (trips < MOST_TRIPS && NativeMachine.nowNs() - began < FOR_NS) {
                        val start = NativeMachine.nowNs()
                        IoUringManager.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) }
                        times.add(NativeMachine.nowNs() - start)
                        trips++
                    }
                    readers.cancelAndJoin()
                }
                Outcome.Ok
            }.fold({ }, { error("$it") })
        val seconds = (NativeMachine.nowNs() - began) / 1e9
        println(
            "RING-DELAY-LARGE $load: p50 ${times.at(0.5) / 1000} us, p99 ${times.at(0.99) / 1000}, p99.9 ${times.at(0.999) / 1000}, most " +
                "${times.at(1.0) / 1000}; ${(read.sum() / MIB / seconds).toLong()} MiB/s read meanwhile",
        )
    }
    seat.close()
    close(hint)
}

private const val FILE = 256 * MIB
private const val MOST_TRIPS = 400_000
private const val FOR_NS = 3_000_000_000L
