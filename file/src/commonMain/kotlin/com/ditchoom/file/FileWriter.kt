@file:OptIn(InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.ByteOut
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ScopedSends
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Outcome

/**
 * A byte sink into a file: every [com.ditchoom.io.send] lands after the one before, from [position], and is whole. Sends
 * from many coroutines each go out whole, one after another. A send fails as the file's write does (the volume full is
 * [FileFailure.NoSpace]); a file never makes a send wait, so [writePolicy] does not bound a disk.
 */
@ExperimentalIoApi
class FileWriter internal constructor(
    start: FilePosition,
    private val put: suspend (FilePosition, ReadBuffer) -> Outcome<FilePosition>,
) : ByteOut {
    /** Where the next send lands: after every byte the sends so far stored. */
    var position: FilePosition = start
        private set

    override val writePolicy: Deadline = Deadline.UntilClosed

    @InternalIoApi
    override val scopedSends: ScopedSends =
        ScopedSends { bytes, _ ->
            put(position, bytes).fold({
                position = it
                Outcome.Ok
            }, { Outcome.failed(if (it === FileFailure.Closed) End.WeClosed(EndCode.None) else it) })
        }
}

/** A sink that writes [from] on, each send after the last. */
@ExperimentalIoApi
fun WriteScope.writer(from: FilePosition = FilePosition.Start): FileWriter =
    FileWriter(from) { at, bytes ->
        write(at, bytes).fold({ Outcome.ok(at + it) }, { Outcome.failed(it) })
    }

/**
 * A sink that appends: each send lands whole at the end of the file, after every append before it. Its [FileWriter.position]
 * is the end of the file as of its last send.
 */
@ExperimentalIoApi
fun AppendScope.appender(): FileWriter =
    FileWriter(FilePosition.Start) { _, bytes ->
        val size = bytes.remaining().bytes
        append(bytes).fold({ Outcome.ok(it + size) }, { Outcome.failed(it) })
    }
