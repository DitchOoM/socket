@file:OptIn(InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.ForeignMemory
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.OsCode
import com.ditchoom.io.descriptorExhaustion
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import java.io.IOException
import java.nio.channels.AsynchronousCloseException
import java.nio.channels.ClosedChannelException
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryIteratorException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.ReadOnlyFileSystemException

/** Runs [body], answering what it answers, or the typed failure of the exception it threw. */
internal inline fun <T> guard(
    at: FilePath,
    body: () -> Outcome<T, Failure>,
): Outcome<T, Failure> =
    try {
        // On the file lane, before the first pooled buffer of a process that opened no socket.
        ForeignMemory.first()
        body()
    } catch (e: Exception) {
        Outcome.failed(e.toFailure(at))
    }

/**
 * Runs [open], which makes the file [p] and must find nothing there. Windows denies it where a directory has the name, and does not say that
 * something does: a denial with something at [p] is a name that is taken, as on every other system.
 */
internal inline fun <T> madeNew(
    p: Path,
    open: () -> T,
): T =
    try {
        open()
    } catch (e: AccessDeniedException) {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) throw e
        throw FileAlreadyExistsException("$p").apply { initCause(e) }
    }

/** Runs [open], which opens [p] and makes it as [create] says: [madeNew] where nothing may be there. */
internal inline fun <T> madeAs(
    create: Create,
    p: Path,
    open: () -> T,
): T = if (create == Create.New) madeNew(p, open) else open()

/** The typed failure of a JDK file exception. See [JvmFileEngine] for where the reason texts come from. */
internal fun Exception.toFailure(at: FilePath): Failure =
    when (this) {
        is NoSuchFileException -> FileFailure.NotFound(at)
        is FileAlreadyExistsException -> FileFailure.AlreadyExists(at)
        is AccessDeniedException -> FileFailure.AccessDenied(at)
        is DirectoryNotEmptyException -> FileFailure.NotEmpty(at)
        is NotDirectoryException -> FileFailure.WrongKind(at, FileKind.File)
        is ReadOnlyFileSystemException -> FileFailure.ReadOnlyVolume
        is ClosedChannelException, is AsynchronousCloseException -> FileFailure.Closed
        // A listing that breaks off: the reason is inside.
        is DirectoryIteratorException -> (cause as Exception).toFailure(at)
        is FileSystemException -> reasonFailure(at, reason.orEmpty())
        is IOException -> reasonFailure(at, message.orEmpty())
        is SecurityException -> FileFailure.AccessDenied(at)
        else -> FileFailure.PlatformSaid(this::class.simpleName.orEmpty())
    }

/**
 * The errors the JDK tells by text alone: `strerror` of the number, or on Windows the system's message for it. The [english] words, and the
 * numbers to ask this system for its own words, which are in the user's language: [linux], [mac] and [windows] (`winerror.h`).
 */
private enum class Told(
    val english: List<String>,
    val linux: Int,
    val mac: Int,
    val windows: List<Int>,
) {
    NoSpace(listOf("No space left", "not enough space"), 28, 28, listOf(112, 39)),
    Quota(listOf("Disk quota"), 122, 69, listOf(1295)),
    ProcessTable(listOf("Too many open files"), 24, 24, listOf(4)),
    SystemTable(listOf("File table overflow", "Too many open files in system"), 23, 23, emptyList()),
    IsDirectory(listOf("Is a directory"), 21, 21, emptyList()),
    NoDirectory(listOf("Not a directory"), 20, 20, listOf(267)),
    NotEmpty(listOf("Directory not empty", "directory is not empty"), 39, 66, listOf(145)),
    ReadOnly(listOf("Read-only file system", "write protected"), 30, 30, listOf(19)),
    CrossDevice(listOf("cross-device"), 18, 18, listOf(17)),
    Denied(listOf("Permission denied"), 13, 13, listOf(5)),
    NotPermitted(listOf("Operation not permitted"), 1, 1, emptyList()),
    ;

    fun failure(at: FilePath): Failure =
        when (this) {
            NoSpace, Quota -> FileFailure.NoSpace(ByteCount.ZERO)
            ProcessTable -> FileFailure.OutOfDescriptors(descriptorExhaustion(DescriptorTable.Process))
            SystemTable -> FileFailure.OutOfDescriptors(descriptorExhaustion(DescriptorTable.System))
            IsDirectory -> FileFailure.WrongKind(at, FileKind.Directory)
            NoDirectory -> FileFailure.WrongKind(at, FileKind.File)
            NotEmpty -> FileFailure.NotEmpty(at)
            ReadOnly -> FileFailure.ReadOnlyVolume
            CrossDevice -> FileFailure.CrossDevice(at, at)
            Denied, NotPermitted -> FileFailure.AccessDenied(at)
        }
}

/** The typed failure of the error [number] a system call gave on Linux. */
internal fun numberedFailure(
    number: Int,
    at: FilePath,
): Failure =
    when (number) {
        ENOENT -> FileFailure.NotFound(at)
        EEXIST -> FileFailure.AlreadyExists(at)
        else -> Told.entries.firstOrNull { it.linux == number }?.failure(at) ?: FileFailure.Os(OsCode(number))
    }

private const val ENOENT = 2
private const val EEXIST = 17

/** Which numbers this system's errors have. */
internal enum class ErrorNumbers {
    Linux,
    Mac,
    Windows,
    ;

    companion object {
        val here: ErrorNumbers =
            System.getProperty("os.name").orEmpty().let {
                when {
                    it.startsWith("Windows") -> Windows
                    it.startsWith("Mac") -> Mac
                    else -> Linux
                }
            }
    }
}

/** What [reason], the JDK's text, says of [at]; [wordsOf] is this system's own text for one of its error [numbers], empty when it has none to give. */
internal fun reasonFailure(
    at: FilePath,
    reason: String,
    numbers: ErrorNumbers = ErrorNumbers.here,
    wordsOf: (Int) -> String = SystemWords::of,
): Failure {
    // The longest words that fit: "Too many open files" begins "Too many open files in system" too.
    val inEnglish =
        Told.entries
            .flatMap { told -> told.english.map { it to told } }
            .filter { (words, _) -> reason.contains(words, ignoreCase = true) }
            .maxByOrNull { (words, _) -> words.length }
    if (inEnglish != null) return inEnglish.second.failure(at)
    val inItsLanguage =
        Told.entries.firstOrNull { told ->
            val codes =
                when (numbers) {
                    ErrorNumbers.Linux -> listOf(told.linux)
                    ErrorNumbers.Mac -> listOf(told.mac)
                    ErrorNumbers.Windows -> told.windows
                }
            codes.map(wordsOf).any { it.isNotEmpty() && reason.trim() == it }
        }
    return inItsLanguage?.failure(at) ?: FileFailure.PlatformSaid(reason)
}

/** The words this system has for its errors, in the language this process runs in. */
internal expect object SystemWords {
    /** The text of the error [code], or an empty one. */
    fun of(code: Int): String
}
