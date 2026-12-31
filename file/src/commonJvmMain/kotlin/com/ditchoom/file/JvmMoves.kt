package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Renames [from] to [to], whose paths the caller calls [at] and [onto], by one call that replaces a file at [to] or refuses.
 *
 * [onWindows] is a parameter so that the rules for Windows run, over real files, on every host.
 */
internal fun moved(
    from: Path,
    to: Path,
    at: FilePath,
    onto: FilePath,
    onWindows: Boolean = File.separatorChar == '\\',
): Outcome<Unit, Failure> =
    try {
        if (onWindows) moveOnWindows(from, to) else Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
        Outcome.Ok
    } catch (_: AtomicMoveNotSupportedException) {
        Outcome.failed(FileFailure.CrossDevice(at, onto))
    } catch (e: Exception) {
        val said = e.toFailure(at)
        Outcome.failed((if (onWindows) named(said, from, to, onto) else said).ofMoveTo(onto))
    }

/**
 * An atomic move on Windows is `MoveFileEx` with its replace flag, and that puts a directory over a file: the file is gone (measured on Windows 11
 * with JDK 25), where every other system refuses. To look first and move then would lose a file that another program makes in between. So a
 * directory is moved by the JDK's plain move, whose `MoveFileEx` has no flag and refuses by itself, in the kernel, whatever is at [to]
 * (the same in JDK 17, 21 and 25). The plain move has two habits this contract does not have, and both are asked for before it:
 *
 * - It calls a move onto the same directory done and renames nothing, so a change of case alone (`Dir` to `dir`) would be lost: that one is
 *   the atomic move, which has no file to replace, since what is at [to] is the directory itself.
 * - It makes an empty directory anew on another volume. Where the two volumes' serial numbers differ the atomic move is asked, which
 *   leaves a volume for no directory and says so. Where only their names differ (a drive letter given by `SUBST`, two shares of one server) the
 *   plain move is made: it still replaces nothing, a directory with entries still stays where it is, and only an empty one can arrive as a
 *   new directory.
 *
 * What [from] is is read before the move, and what cannot be read is not moved. That is the one thing looked at first: a file at [from] that
 * another program swaps for a directory in that moment is moved as the file it was.
 */
private fun moveOnWindows(
    from: Path,
    to: Path,
) {
    val directory = Files.readAttributes(from, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).isDirectory
    if (!directory || isTheSameDirectory(from, to) || areOnOtherVolumes(from, to)) {
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
        return
    }
    try {
        Files.move(from, to)
    } catch (e: DirectoryNotEmptyException) {
        // Said only of a move to another volume, where the JDK would have had to copy what is in it.
        throw AtomicMoveNotSupportedException("$from", "$to", "another volume").apply { initCause(e) }
    }
}

/** Whether [to] is another spelling of the directory [from]. A link at [to] that leads there is not: it is something else in the way. */
private fun isTheSameDirectory(
    from: Path,
    to: Path,
): Boolean =
    try {
        Files.isSameFile(from, to) && Files.isDirectory(to, LinkOption.NOFOLLOW_LINKS)
    } catch (_: IOException) {
        false
    }

/** Whether the directories that hold [from] and [to] are known to be on two volumes. */
private fun areOnOtherVolumes(
    from: Path,
    to: Path,
): Boolean =
    try {
        val one = Files.getFileStore(holderOf(from))
        val other = Files.getFileStore(holderOf(to))
        one != other && one.getAttribute(VOLUME_SERIAL) != other.getAttribute(VOLUME_SERIAL)
    } catch (_: IOException) {
        false
    }

private fun holderOf(path: Path): Path = path.toAbsolutePath().let { it.parent ?: it }

/** The JDK's name for the serial number of a Windows volume. */
private const val VOLUME_SERIAL = "volume:vsn"

/** [said] with the name of what is at [to], the path [at], when that was in the way. */
private fun named(
    said: Failure,
    from: Path,
    to: Path,
    at: FilePath,
): Failure = obstacleOnWindows(said, atEnd(from), atEnd(to), at) { hasEntries(to) }

private fun atEnd(path: Path): AtEnd =
    try {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (attributes.isDirectory) AtEnd.Directory else AtEnd.Other
    } catch (_: NoSuchFileException) {
        AtEnd.Nothing
    } catch (_: IOException) {
        AtEnd.Unreadable
    }

private fun hasEntries(directory: Path): Boolean =
    try {
        Files.newDirectoryStream(directory).use { it.iterator().hasNext() }
    } catch (_: IOException) {
        false
    }
