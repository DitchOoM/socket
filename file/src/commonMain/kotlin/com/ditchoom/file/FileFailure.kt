package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.OsCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.UserAction
import com.ditchoom.outcome.Value
import com.ditchoom.outcome.passes
import kotlin.jvm.JvmInline

/**
 * Every way a file operation fails, typed: each leaf has its [kind] and holds plain data, nothing a caller must parse. A failure the system gave that
 * no case names is [Os], with the platform's own number: never a string. Nothing here is thrown; only cancellation is.
 */
@ExperimentalIoApi
@OptIn(ProtocolAuthor::class)
sealed interface FileFailure : Failure {
    /** No file or directory at [path], or one of its directories is missing. */
    @Value
    class NotFound(
        val path: FilePath,
    ) : FileFailure,
        FileNotOpened,
        PathNotRead,
        PathNotChanged,
        DirectoryNotSynced,
        WholeFileNotRead {
        override val kind: FailureKind get() = FailureKind.declined

        override fun toString(): String = "Failure/File/NotFound(path=$path)"
    }

    /** Something is at [path] already, where the call required nothing to be. */
    @Value
    class AlreadyExists(
        val path: FilePath,
    ) : FileFailure,
        FileNotOpened,
        PathNotChanged {
        override val kind: FailureKind get() = FailureKind.declined

        override fun toString(): String = "Failure/File/AlreadyExists(path=$path)"
    }

    /** The system refuses this process the file at [path]. */
    @Value
    class AccessDenied(
        val path: FilePath,
    ) : FileFailure,
        FileNotOpened,
        PathNotRead,
        PathNotChanged,
        DirectoryNotSynced,
        FileNotRead,
        FileNotWritten,
        FileNotAppended,
        WholeFileNotRead {
        override val kind: FailureKind get() = FailureKind.declined

        override fun toString(): String = "Failure/File/AccessDenied(path=$path)"
    }

    /** [path] is a [found] where the call needed the other kind (`EISDIR`, `ENOTDIR`). */
    @Value
    class WrongKind(
        val path: FilePath,
        val found: FileKind,
    ) : FileFailure,
        FileNotOpened,
        PathNotRead,
        PathNotChanged,
        DirectoryNotSynced,
        WholeFileNotRead {
        override val kind: FailureKind get() = FailureKind.declined

        override fun toString(): String = "Failure/File/WrongKind(path=$path, found=$found)"
    }

    /** The directory at [path] has entries, where the call needed it empty. */
    @Value
    class NotEmpty(
        val path: FilePath,
    ) : FileFailure,
        PathNotChanged {
        override val kind: FailureKind get() = FailureKind.declined

        override fun toString(): String = "Failure/File/NotEmpty(path=$path)"
    }

    /** [from] and [to] are on different volumes: a rename cannot move it, so a copy then a delete must. */
    @Value
    class CrossDevice(
        val from: FilePath,
        val to: FilePath,
    ) : FileFailure,
        PathNotChanged {
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun toString(): String = "Failure/File/CrossDevice(from=$from, to=$to)"
    }

    /** The volume takes no writes. */
    data object ReadOnlyVolume :
        FileFailure,
        FileNotOpened,
        PathNotChanged,
        FileNotWritten,
        FileNotAppended {
        override val kind: FailureKind get() = FailureKind.declined

        override fun toString(): String = "Failure/File/ReadOnlyVolume"
    }

    /**
     * This platform's engine, or this volume, has no [what]: a browser has no file system at all, a network volume may keep no locks
     * ([FileFeature.VolumeLocks]), and where no lock can be had whether somebody uses a path is not known.
     */
    @Value
    class Unsupported(
        val what: FileFeature,
    ) : FileFailure,
        FileNotOpened,
        PathNotRead,
        PathNotChanged,
        DirectoryNotSynced,
        WholeFileNotRead {
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun toString(): String = "Failure/File/Unsupported(what=$what)"
    }

    /**
     * A replace failed for [why], and its new file at [left] could not be removed, for [removal]: it stays beside the file, whose content
     * is untouched. Nothing else removes it, so it is the caller's to remove (or the next [FileSystem.replace] of the path goes on beside it).
     */
    @Value
    class NewFileLeftBehind(
        val left: FilePath,
        val why: Failure,
        val removal: Failure,
    ) : FileFailure {
        override val kind: FailureKind get() = why.kind

        override fun toString(): String = "Failure/File/NewFileLeftBehind(left=$left, why=$why, removal=$removal)"
    }

    /** A call on a handle after it was closed. */
    data object Closed :
        FileFailure,
        FileNotRead,
        FileNotWritten,
        FileNotAppended,
        FileNotSynced {
        override val kind: FailureKind get() = FailureKind.stopped

        override fun toString(): String = "Failure/File/Closed"
    }

    /**
     * A sync failed, for [why]: what was written since the last sync that succeeded may never reach the disk, and nobody can say which
     * bytes. Final for this open file: every later append, write and sync answers this same failure, because a system may drop the
     * unwritten pages with the error and report success the next time (Linux does). Trying again is no way out: treat what was
     * not yet synced as lost, and write what must last into a new file. Reading the file back proves nothing, since the bytes can
     * still be in the system's memory and not on the disk.
     */
    @Value
    class SyncFailed(
        val why: Failure,
    ) : FileFailure,
        DirectoryNotSynced,
        FileNotWritten,
        FileNotAppended,
        FileNotSynced {
        override val kind: FailureKind get() = FailureKind.unexpected

        override fun toString(): String = "Failure/File/SyncFailed(why=$why)"
    }

    /**
     * An append did not come as far as it was asked to, for [why], and [stored] of its bytes are in the file, from [at] on. When those are
     * all of them, the record is there whole and [why] is about its durability alone. When they are fewer, the record is torn, and the
     * next append lands behind the torn part: append the rest of the same bytes (their positions stand at it), or cut the file back to
     * [at] if nobody else writes to it. Appending all of it again makes a second copy, so its [kind] never says "again soon": where [why]
     * passes by itself (a lane that was full), it is [FailureKind.WrongCall], since the same call is wrong now; else it is [why]'s. An append
     * that stored nothing fails with its reason itself.
     */
    @Value
    class AppendFailed(
        val at: FilePosition,
        val stored: ByteCount,
        val why: Failure,
    ) : FileFailure,
        FileNotAppended {
        @OptIn(InternalOutcomeApi::class)
        override val kind: FailureKind get() = if (why.kind.passes) FailureKind.wrongCall else why.kind

        override fun toString(): String = "Failure/File/AppendFailed(at=$at, stored=$stored, why=$why)"
    }

    /**
     * The volume does not keep the durability [asked] for: its syncs reach [reached], which is less ([Durability] says which volumes do that).
     * The bytes are written and handed to the volume, no sync failed, and the open file goes on. A program that can live with [reached] asks for
     * it.
     */
    @Value
    class NotDurable(
        val asked: Durability,
        val reached: Durability,
    ) : FileFailure,
        DirectoryNotSynced,
        FileNotAppended,
        FileNotSynced {
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun toString(): String = "Failure/File/NotDurable(asked=$asked, reached=$reached)"
    }

    /**
     * A replace put the new file at [path], whole and as durable as it was asked to be, but its name is not, for [why]: after a power loss the
     * old file may be at [path] again, whole. On Windows this is every replace with a durability, because a program there has no way to make
     * a name durable ([FileFeature.DirectorySync]).
     */
    @Value
    class NameNotDurable(
        val path: FilePath,
        val why: Failure,
    ) : FileFailure {
        override val kind: FailureKind get() = why.kind

        override fun toString(): String = "Failure/File/NameNotDurable(path=$path, why=$why)"
    }

    /** Somebody has the lock of [path]: another process, or this one in another [lock]. */
    @Value
    class Locked(
        val path: FilePath,
    ) : FileFailure,
        FileNotOpened {
        override val kind: FailureKind get() = FailureKind.busy

        override fun toString(): String = "Failure/File/Locked(path=$path)"
    }

    /**
     * The volume is full (`ENOSPC`, `EDQUOT`): [written] bytes of the failed write are stored, the rest are not, and a
     * write that follows once space is freed starts where those end.
     */
    @Value
    class NoSpace(
        val written: ByteCount,
    ) : FileFailure,
        FileNotOpened,
        PathNotChanged,
        FileNotWritten,
        FileNotAppended,
        FileNotClosed {
        override val kind: FailureKind get() = FailureKind.needsUser(UserAction.FreeSpace)

        override fun toString(): String = "Failure/File/NoSpace(written=$written)"
    }

    /** No file descriptor was left to open the file with; [why] says whose table was full. */
    @Value
    class OutOfDescriptors(
        val why: DescriptorExhaustion,
    ) : FileFailure,
        FileNotOpened,
        PathNotRead,
        DirectoryNotSynced,
        WholeFileNotRead {
        override val kind: FailureKind get() = FailureKind.busy

        override fun toString(): String = "Failure/File/OutOfDescriptors(why=$why)"
    }

    /** The lane that runs blocking file calls is full: retry once some finish. */
    data object Busy :
        FileFailure,
        FileNotOpened,
        PathNotRead,
        PathNotChanged,
        DirectoryNotSynced,
        FileNotRead,
        FileNotWritten,
        FileNotAppended,
        FileNotSynced,
        WholeFileNotRead {
        override val kind: FailureKind get() = FailureKind.busy

        override fun toString(): String = "Failure/File/Busy"
    }

    /**
     * A read that hands the bytes over in place (`read(at, length) { }`) began at or past the end of the file, so there was nothing to hand
     * over and the block did not run. The file is open and can be read again: it may have grown.
     */
    data object EndOfFile :
        FileFailure,
        FileNotRead {
        override val kind: FailureKind get() = FailureKind.declined

        override fun toString(): String = "Failure/File/EndOfFile"
    }

    /** The file holds [size] bytes where the call took [max] at most, so none of it was read. */
    @Value
    class LargerThanAsked(
        val size: Long,
        val max: Long,
    ) : FileFailure,
        WholeFileNotRead {
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun toString(): String = "Failure/File/LargerThanAsked(size=$size, max=$max)"
    }

    /** The system failed the call with [code], an error that no other case names. */
    @Value
    class Os(
        val code: OsCode,
    ) : FileFailure,
        FileNotOpened,
        PathNotRead,
        PathNotChanged,
        DirectoryNotSynced,
        FileNotRead,
        FileNotWritten,
        FileNotAppended,
        FileNotClosed,
        WholeFileNotRead {
        override val kind: FailureKind get() = FailureKind.unexpected

        override fun toString(): String = "Failure/File/Os(code=$code)"
    }

    /**
     * The platform failed the call and said so without a number: [detail] is the platform's own text (the JDK's reason, an
     * exception's type), for a person reading a log. It carries no path and never a byte of a file. Not a case to match on:
     * a failure that has a number is [Os].
     */
    @Value
    class PlatformSaid(
        val detail: String,
    ) : FileFailure,
        FileNotOpened,
        PathNotRead,
        PathNotChanged,
        DirectoryNotSynced,
        FileNotRead,
        FileNotWritten,
        FileNotAppended,
        FileNotClosed,
        WholeFileNotRead {
        override val kind: FailureKind get() = FailureKind.unexpected

        override fun toString(): String = "Failure/File/PlatformSaid(detail=$detail)"
    }
}

/** This failure of a move to [to]: what was in the way was there, and not at the path that was to be moved. */
internal fun Failure.ofMoveTo(to: FilePath): Failure =
    when (this) {
        is FileFailure.WrongKind -> FileFailure.WrongKind(to, found)
        is FileFailure.NotEmpty -> FileFailure.NotEmpty(to)
        is FileFailure.AlreadyExists -> FileFailure.AlreadyExists(to)
        else -> this
    }

/** The failure of an append of whose bytes [stored] landed, from [at] on, before [why]. */
internal fun appendFailure(
    at: FilePosition,
    stored: ByteCount,
    why: Failure,
): FileNotAppended = if (stored == ByteCount.ZERO) why.asFileNotAppended() else FileFailure.AppendFailed(at, stored, why)

/** What a file system can lack, named in [FileFailure.Unsupported]. An open set. */
@ExperimentalIoApi
@JvmInline
value class FileFeature(
    val id: Int,
) {
    override fun toString(): String =
        when (this) {
            FileSystem -> "FileSystem"
            Directories -> "Directories"
            DirectorySync -> "DirectorySync"
            Locks -> "Locks"
            VolumeLocks -> "VolumeLocks"
            else -> "FileFeature($id)"
        }

    companion object {
        /** Any file at all: a browser has none. */
        val FileSystem: FileFeature = FileFeature(1)

        /** Directories: listing, creating and moving them. */
        val Directories: FileFeature = FileFeature(2)

        /** Syncing a directory ([FileSystem.syncDirectory]): Windows gives a program no way to. */
        val DirectorySync: FileFeature = FileFeature(3)

        /** File locks ([FileSystem.lock]): the platform gives this engine none (Node on anything but Linux and macOS). */
        val Locks: FileFeature = FileFeature(4)

        /** File locks on this path's volume: it keeps none, or (Node on Linux) is not one of the local file systems on which an owner's death can be proven. */
        val VolumeLocks: FileFeature = FileFeature(5)
    }
}
