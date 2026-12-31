@file:OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.ByteOut
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.UnqueuedSends
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.Outcome

/**
 * A byte sink into a file: every [write][com.ditchoom.io.write] lands after the one before, from [position], and is whole. Writes
 * from many coroutines each go out whole, one after another. Success says that the system has the bytes: a crash of the app loses nothing of them.
 * It does not say that they are safely on the disk, and a power loss may lose them: that is what [WriteScope.sync] and [AppendScope.sync] are for,
 * with a [Durability].
 *
 * A file has no queue of ours. [com.ditchoom.io.queue] does here what a write does, and [com.ditchoom.io.flush] answers at once: it puts nothing
 * on the disk. A write fails as the file's write does (the volume full is
 * [FileFailure.NoSpace]); a file never makes a write wait, so [writePolicy] does not bound a disk.
 */
@ExperimentalIoApi
class FileWriter internal constructor(
    start: FilePosition,
    memory: BufferFactory,
    private val put: suspend (FilePosition, ReadBuffer) -> Outcome<FilePosition, Failure>,
) : ByteOut {
    /** Where the next send lands: after every byte the sends so far stored. */
    var position: FilePosition = start
        private set

    override val writePolicy: Deadline = Deadline.UntilClosed

    @InternalIoApi
    override val scopedSends: ScopedSends =
        UnqueuedSends({ memory }, clock = MonotonicClock) { bytes, _ ->
            put(position, bytes).fold({
                position = it
                Outcome.Ok
            }, {
                Outcome.failed(
                    if (it ===
                        FileFailure.Closed
                    ) {
                        End.WeClosed(EndCode.None)
                    } else {
                        End.Lost(FileLoss.WriteFailed, LossCause.Failed(it))
                    },
                )
            })
        }
}

/** A sink that writes [from] on, each send after the last. */
@ExperimentalIoApi
fun WriteScope.writer(from: FilePosition = FilePosition.Start): FileWriter =
    sink(from) { at, bytes ->
        write(at, bytes).fold({ Outcome.ok(at + it) }, { Outcome.failed(it) })
    }

/**
 * A sink that appends: each send lands whole at the end of the file, after every append before it. Its [FileWriter.position]
 * is the end of the file as of its last send.
 */
@ExperimentalIoApi
fun AppendScope.appender(): FileWriter =
    sink(FilePosition.Start) { _, bytes ->
        val size = bytes.remaining().bytes
        append(bytes).fold({ Outcome.ok(it + size) }, { Outcome.failed(it) })
    }

/** Nobody closes a writer, so it has no memory of its own to give back at an end: a write is built in the shared pool, which has it back after. */
private fun sink(
    from: FilePosition,
    memory: BufferFactory = BufferPool.io,
    put: suspend (FilePosition, ReadBuffer) -> Outcome<FilePosition, Failure>,
): FileWriter = FileWriter(from, memory, put)
