package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Failure

/** What is at one end of a move, looked at without following a link. */
internal enum class AtEnd {
    Nothing,
    Directory,

    /** A file, a link or anything else that is no directory. */
    Other,

    /** Something the system does not let this process look at. */
    Unreadable,
}

/**
 * What a move that something was in the way of says on Windows. The rename there answers every obstacle (a directory where a file goes, a file
 * where a directory goes, a directory with entries in it) with "access denied" or "already exists", where the other systems have a number for
 * each, and the contract of [FileSystem.move] names the obstacle. So such an answer is read again with what is at the two ends, [from] and [to]
 * (the path [at]). Any other failure, and one with no such obstacle behind it (a file the user may not move), is [said] as it was.
 *
 * It only words a move that has failed: nothing here decides whether one is made.
 */
internal inline fun obstacleOnWindows(
    said: Failure,
    from: AtEnd,
    to: AtEnd,
    at: FilePath,
    hasEntries: () -> Boolean,
): Failure =
    when {
        said !is FileFailure.AccessDenied && said !is FileFailure.AlreadyExists -> said
        from == AtEnd.Directory && to == AtEnd.Other -> FileFailure.WrongKind(at, FileKind.File)
        from == AtEnd.Directory && to == AtEnd.Directory -> if (hasEntries()) FileFailure.NotEmpty(at) else FileFailure.AlreadyExists(at)
        from == AtEnd.Other && to == AtEnd.Directory -> FileFailure.WrongKind(at, FileKind.Directory)
        else -> said
    }
