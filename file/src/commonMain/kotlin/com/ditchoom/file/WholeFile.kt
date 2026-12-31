@file:OptIn(InternalIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome

/**
 * Reads all of the small file at [path], such as a certificate or a key, into one buffer of this file system's memory
 * ([FileSystem.withBufferFactory]), ready to read. The buffer is the caller's: free it with `freeNativeMemory` when it has been used. For a
 * key, a file system with a `secure` factory wipes it then.
 *
 * ```kotlin given="chainPath: FilePath, keyPath: FilePath"
 * val files = FileSystem.System
 * val chain = files.readWhole(chainPath, atMost = 1.MiB).orReturn { return Outcome.failed(it) }
 * val key = files.readWhole(keyPath, atMost = 1.MiB).orReturn { return Outcome.failed(it) }
 * val identity = TlsIdentity.pem(chain, key)
 * ```
 *
 * A file larger than [atMost] is not read: [FileFailure.LargerThanAsked]. One that shrinks or grows meanwhile is read as far as it goes, up to [atMost]. For a
 * large file, [read] and [reader] take it in pieces.
 */
@ExperimentalIoApi
suspend fun FileSystem.readWhole(
    path: FilePath,
    atMost: ByteCount,
): Outcome<PlatformBuffer, WholeFileNotRead> =
    read(path) {
        var expected = size().fold({ it.inWholeBytes }, { return@read Outcome.failed(it) })
        while (expected <= atMost.inWholeBytes) {
            // One byte more than the file: a read that leaves room has seen the end.
            val whole = bufferFactory.allocate((expected + 1).bytes)
            var given = false
            try {
                if (readToEnd(whole).fold({ it }, { return@read Outcome.failed(it) }) && whole.position() <= atMost.inWholeBytes) {
                    whole.resetForRead()
                    given = true
                    return@read Outcome.ok(whole)
                }
                // It is longer than it said: it grew, or it is one whose size the system does not tell (/proc). Once more, with twice the room.
                val got = whole.position().toLong()
                val room = if (got > atMost.inWholeBytes) got else minOf(got * 2, atMost.inWholeBytes)
                expected = maxOf(size().fold({ it.inWholeBytes }, { return@read Outcome.failed(it) }), room)
            } finally {
                if (!given) whole.freeNativeMemory()
            }
        }
        Outcome.failed(FileFailure.LargerThanAsked(expected, atMost.inWholeBytes))
    }.asWholeFileNotRead()

/** Reads the file from its start into [whole], and answers whether it ended before the room did. */
private suspend fun ReadScope.readToEnd(whole: PlatformBuffer): Outcome<Boolean, Failure> {
    while (true) {
        when (read(FilePosition.Start + whole.position().bytes, whole).fold({ it }, { return Outcome.failed(it) })) {
            ReadAt.End -> return Outcome.ok(true)
            ReadAt.NoRoom -> return Outcome.ok(false)
        }
    }
}
