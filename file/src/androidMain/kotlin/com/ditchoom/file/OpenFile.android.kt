@file:OptIn(InternalBufferApi::class)

package com.ditchoom.file

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.ditchoom.buffer.CachedFileRead
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import java.io.FileInputStream
import java.nio.channels.FileChannel
import java.nio.file.Paths
import java.nio.file.StandardOpenOption

/**
 * Opened with `open(2)`, since a channel does not tell its descriptor and reads of the page cache need it. The channel is made of the same open
 * file, so both always speak of the same one, whatever happens to the path.
 *
 * This runs on the [lane], so what it reads from the disk is read there: the library of the cache reads is loaded here, and not by the first
 * read of the process on whatever thread asks it. A file that this call made ([Create.New]) and could not finish opening is not left behind.
 */
internal actual fun openFile(
    path: FilePath,
    opening: Opening,
    lane: FileLane,
): Outcome<OpenFile, Failure> {
    CachedFileRead.load()
    val how =
        when (opening) {
            Opening.Read -> OsConstants.O_RDONLY
            is Opening.ReadWrite ->
                OsConstants.O_RDWR or
                    when (opening.create) {
                        Create.IfMissing -> OsConstants.O_CREAT
                        Create.New -> OsConstants.O_CREAT or OsConstants.O_EXCL
                        Create.Existing -> 0
                    }
        }
    val opened =
        try {
            Os.open(path.text, how or OsConstants.O_CLOEXEC, READ_AND_WRITE_FOR_ALL)
        } catch (e: ErrnoException) {
            return Outcome.failed(numberedFailure(e.errno, path))
        }
    // Made by this call, and so nobody's but its own: with O_EXCL a file that is there already is a failure of the open itself.
    val made = opening is Opening.ReadWrite && opening.create == Create.New
    try {
        // The number is only to be had from a ParcelFileDescriptor, which takes a FileDescriptor by a copy of its own.
        val descriptor =
            try {
                ParcelFileDescriptor.dup(opened)
            } finally {
                closeQuietly(opened)
            }
        try {
            val channel =
                when (opening) {
                    Opening.Read -> FileInputStream(descriptor.fileDescriptor).channel
                    // A stream's channel goes one way only. This is the kernel's own name for the file that is open, so no other can come of it.
                    is Opening.ReadWrite ->
                        FileChannel.open(Paths.get("/proc/self/fd/${descriptor.fd}"), StandardOpenOption.READ, StandardOpenOption.WRITE)
                }
            return Outcome.ok(
                OpenFile(channel, FileCache.Of(DescriptorReads(OwnDescriptor(descriptor)) { close -> if (!lane.launch(close)) close() })),
            )
        } catch (e: java.io.IOException) {
            descriptor.close()
            throw e
        }
    } catch (e: java.io.IOException) {
        if (made) removeQuietly(path)
        throw e
    }
}

/** What `open` gives a new file before the process's mask, as the JDK does. */
private const val READ_AND_WRITE_FOR_ALL = 438 // 0666

/** The copy keeps the file open, and nothing was written yet that a close could fail for. */
private fun closeQuietly(opened: java.io.FileDescriptor) {
    try {
        Os.close(opened)
    } catch (_: ErrnoException) {
        return
    }
}

/** The file this call made, taken away again: it has no other name or owner yet, and what is left over would make the next `Create.New` fail. */
private fun removeQuietly(path: FilePath) {
    try {
        Os.remove(path.text)
    } catch (_: ErrnoException) {
        return
    }
}

private class OwnDescriptor(
    private val descriptor: ParcelFileDescriptor,
) : Descriptor {
    private val number = descriptor.fd

    override fun readCached(
        at: Long,
        address: Long,
        count: Int,
    ): Long = CachedFileRead.read(number, address, count, at).let { if (it == CachedFileRead.NO_LIBRARY) Descriptor.NO_LIBRARY else it }

    override fun close() = descriptor.close()
}
