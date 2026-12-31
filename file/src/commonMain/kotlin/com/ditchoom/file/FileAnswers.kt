package com.ditchoom.file

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome

// The engines map what the system said to a [FileFailure] in one place, for every call; a call names the family of failures it can have
// (FileFailureGroups.kt). These hand the failure of an engine over as that name. A failure that is none of the family's cases (an error the
// system's call has no way to give) is not lost: it is [FileFailure.PlatformSaid] with the call and the kind of failure, which is a case of
// every family but a sync's, where it is the [FileFailure.SyncFailed] it caused. It is a defect of the engine's mapping, and the tests of the engines force each call's cases to keep it out.

/** The failure of a [call] that the engine mapped to [failure], a case that [call] cannot have. */
internal fun unnamed(
    call: String,
    failure: Failure,
): FileFailure.PlatformSaid = FileFailure.PlatformSaid("$call answered ${failure::class.simpleName.orEmpty()}, which it does not name")

internal fun Failure.asFileNotOpened(): FileNotOpened = if (this is FileNotOpened) this else unnamed("open", this)

internal fun Failure.asPathNotRead(): PathNotRead = if (this is PathNotRead) this else unnamed("metadata or listEach", this)

internal fun Failure.asPathNotChanged(): PathNotChanged =
    if (this is PathNotChanged) this else unnamed("createDirectories, delete or move", this)

internal fun Failure.asDirectoryNotSynced(): DirectoryNotSynced = if (this is DirectoryNotSynced) this else unnamed("syncDirectory", this)

internal fun Failure.asFileNotRead(): FileNotRead = if (this is FileNotRead) this else unnamed("read", this)

internal fun Failure.asFileNotWritten(): FileNotWritten = if (this is FileNotWritten) this else unnamed("write", this)

internal fun Failure.asFileNotAppended(): FileNotAppended = if (this is FileNotAppended) this else unnamed("append", this)

// A sync that failed some other way is a failed sync, which is final for the file.
internal fun Failure.asFileNotSynced(): FileNotSynced = if (this is FileNotSynced) this else FileFailure.SyncFailed(this)

internal fun Failure.asFileNotClosed(): FileNotClosed = if (this is FileNotClosed) this else unnamed("close", this)

internal fun Failure.asWholeFileNotRead(): WholeFileNotRead = if (this is WholeFileNotRead) this else unnamed("readWhole", this)

/** This answer with its failure named by [of]: the answer itself when it did not fail, so a call that succeeds allocates nothing more. */
@Suppress("UNCHECKED_CAST")
internal inline fun <T, F : Failure> Outcome<T, Failure>.namedBy(of: (Failure) -> F): Outcome<T, F> =
    fold({ this as Outcome<T, F> }, { Outcome.failed(of(it)) })

internal inline fun <T> Outcome<T, Failure>.asFileNotOpened(): Outcome<T, FileNotOpened> = namedBy { it.asFileNotOpened() }

internal inline fun <T> Outcome<T, Failure>.asPathNotRead(): Outcome<T, PathNotRead> = namedBy { it.asPathNotRead() }

internal inline fun <T> Outcome<T, Failure>.asPathNotChanged(): Outcome<T, PathNotChanged> = namedBy { it.asPathNotChanged() }

internal inline fun <T> Outcome<T, Failure>.asDirectoryNotSynced(): Outcome<T, DirectoryNotSynced> = namedBy { it.asDirectoryNotSynced() }

internal inline fun <T> Outcome<T, Failure>.asFileNotRead(): Outcome<T, FileNotRead> = namedBy { it.asFileNotRead() }

internal inline fun <T> Outcome<T, Failure>.asFileNotWritten(): Outcome<T, FileNotWritten> = namedBy { it.asFileNotWritten() }

internal inline fun <T> Outcome<T, Failure>.asFileNotAppended(): Outcome<T, FileNotAppended> = namedBy { it.asFileNotAppended() }

internal inline fun <T> Outcome<T, Failure>.asFileNotSynced(): Outcome<T, FileNotSynced> = namedBy { it.asFileNotSynced() }

internal inline fun <T> Outcome<T, Failure>.asFileNotClosed(): Outcome<T, FileNotClosed> = namedBy { it.asFileNotClosed() }

internal inline fun <T> Outcome<T, Failure>.asWholeFileNotRead(): Outcome<T, WholeFileNotRead> = namedBy { it.asWholeFileNotRead() }
