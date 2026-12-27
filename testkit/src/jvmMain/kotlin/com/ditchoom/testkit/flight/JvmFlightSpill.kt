package com.ditchoom.testkit.flight

import com.ditchoom.file.path.FilePath
import com.ditchoom.trace.FlightSide
import com.ditchoom.trace.FlightSpill
import com.ditchoom.trace.SpillWrite
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/**
 * Writes a test's ended connections' recordings under [directory] as `<method>.<side>-<seq>.trace`, on one writer thread
 * shared by every spill of the process, so a connection's loop thread hands over a string and never touches a file. The hand-over
 * takes no lock (a lock-based queue parks a loop's thread when a thousand connections end together, and the loop guard reads that as
 * blocking work): a lock-free queue, and the writer, when it finds the queue empty, parks until a hand-over unparks it.
 *
 * The hand-over is bounded: at most [PENDING_BYTES] of text wait for the writer. When it is full an ordinary recording is
 * refused (the ledger counts it, and the bundle says how many) and one that ended in an error is written on the calling thread,
 * which waits for the disk: an error's recording is the one that is never lost, and errors are the rare case. A JVM that is
 * killed leaves every file the writer finished.
 */
internal class JvmFlightSpill(
    private val directory: String,
    private val method: String,
) : FlightSpill {
    override fun write(
        seq: Long,
        side: FlightSide,
        text: String,
        errored: Boolean,
    ): SpillWrite {
        val label = "${if (side == FlightSide.Client) "client" else "server"}-$seq"
        val path = "$directory/$method.$label.trace"
        if (pending.get() + text.length > PENDING_BYTES) {
            if (!errored) return SpillWrite.Refused
            writeNow(path, text)
            return SpillWrite.Queued(filePathOf(path), label)
        }
        pending.addAndGet(text.length.toLong())
        handOver(Task.Write(path, text))
        return SpillWrite.Queued(filePathOf(path), label)
    }

    override fun delete(path: FilePath) {
        handOver(Task.Delete(path.text))
    }

    override fun flush() {
        val done = CountDownLatch(1)
        handOver(Task.Barrier(done))
        done.await(FLUSH_WAIT_SECONDS, TimeUnit.SECONDS)
    }

    private sealed interface Task {
        class Write(
            val path: String,
            val text: String,
        ) : Task

        class Delete(
            val path: String,
        ) : Task

        class Barrier(
            val done: CountDownLatch,
        ) : Task
    }

    private companion object {
        const val PENDING_BYTES = 16L * 1024 * 1024
        const val FLUSH_WAIT_SECONDS = 60L
        val pending = AtomicLong(0)
        val queue = ConcurrentLinkedQueue<Task>()

        /** Queues [task] and wakes the writer; an unpark before the writer parks leaves its permit, so no wake-up is lost. */
        fun handOver(task: Task) {
            queue.add(task)
            LockSupport.unpark(writer)
        }

        fun writeNow(
            path: String,
            text: String,
        ) {
            val file = File(path)
            file.parentFile?.mkdirs()
            jvmWriteTextFile(path, text)
        }

        val writer: Thread =
            Thread({
                while (true) {
                    val task = queue.poll()
                    if (task == null) {
                        LockSupport.park()
                        continue
                    }
                    try {
                        when (task) {
                            is Task.Write -> {
                                try {
                                    writeNow(task.path, task.text)
                                } finally {
                                    pending.addAndGet(-task.text.length.toLong())
                                }
                            }
                            is Task.Delete -> File(task.path).delete()
                            is Task.Barrier -> task.done.countDown()
                        }
                    } catch (failed: Throwable) {
                        // A recording that could not be written is a missing file; the writer goes on with the next.
                        if (task is Task.Barrier) task.done.countDown()
                    }
                }
            }, "flight-spill-writer").apply {
                isDaemon = true
                start()
            }
    }
}
