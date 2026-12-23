@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.benchmark.file

import com.ditchoom.benchmark.file.c.fb_queued
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.set
import kotlinx.coroutines.runBlocking
import platform.darwin.dispatch_async
import platform.darwin.dispatch_queue_create
import platform.posix.free
import platform.posix.malloc
import platform.posix.pread
import platform.posix.pwrite
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

internal actual fun platformContenders(machine: Machine): List<Contender> =
    listOf(
        Queued("queue-pread", usesChannel = 0),
        Queued("dispatch-io", usesChannel = 1),
        SuspendedOnQueue(Caller.OwnThread),
        SuspendedOnQueue(Caller.Default),
    )

internal actual suspend fun alone(
    name: String,
    dir: String,
): Unit = error("no such measurement here: $name")

/** Positioned calls from a serial queue, as a connection's: on a disk queue and back, or through a `dispatch_io` channel. */
private class Queued(
    override val name: String,
    private val usesChannel: Int,
) : Contender {
    override fun does(shape: Shape): Boolean = !shape.isLog && !shape.isSocket

    override suspend fun run(
        shape: Shape,
        dir: String,
        times: Times,
    ) = withFiles(shape, dir, times) { fds, places, took ->
        fb_queued(usesChannel, fds, shape.files, if (shape.what == What.Write) 1 else 0, shape.chunk, shape.ops, places, took)
    }
}

/** The plain call on a dispatch queue of its own, from a suspended coroutine: what the engine would cost with a queue for its lane. */
private class SuspendedOnQueue(
    private val caller: Caller,
) : Contender {
    override val name = "coroutine-queue${caller.text}"
    private val disk = dispatch_queue_create("fb.coroutine", null)

    override fun does(shape: Shape): Boolean = !shape.isLog && !shape.isSocket && shape.files == 1

    override suspend fun run(
        shape: Shape,
        dir: String,
        times: Times,
    ) = withFiles(shape, dir, times) { fds, places, took ->
        val waited = LongArray(shape.ops)
        val memory = malloc(shape.chunk.convert())
        // Not suspend itself: withFiles holds native memory for the length of the block.
        runBlocking {
            caller.calls {
                repeat(shape.ops) {
                    val start = NativeMachine.nowNs()
                    suspendCoroutine { next ->
                        dispatch_async(disk) {
                            val size: ULong = shape.chunk.convert()
                            val done =
                                if (shape.what ==
                                    What.Write
                                ) {
                                    pwrite(fds[0], memory, size, places[it])
                                } else {
                                    pread(fds[0], memory, size, places[it])
                                }
                            check(done == size.toLong())
                            next.resume(Unit)
                        }
                    }
                    waited[it] = NativeMachine.nowNs() - start
                }
            }
        }
        free(memory)
        for (i in 0 until shape.ops) took[i] = waited[i]
        0
    }
}
