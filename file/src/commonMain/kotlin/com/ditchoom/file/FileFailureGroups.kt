package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.ProtocolAuthor

// What a call on a file can answer, one type for each family of calls. A call names only the failures its family can have, so a `when` over
// its answer needs no `else`, and a case that the family cannot have (a lock held by another, an append that tore) is not in it. Every type is
// a [FileFailure], so whoever does not care keeps the wide `Failure`. A case is a member of every family it can arise in, and each case below
// says in which call that is.
//
// ```text
// call                                                    answers
// openRead, openWrite, openAppend, openReplacement, lock  FileNotOpened
// metadata, listEach                                      PathNotRead
// createDirectories, delete, move                         PathNotChanged
// syncDirectory                                           DirectoryNotSynced
// ReadScope.size, read, read(at, length) { }, readChunk   FileNotRead
// WriteScope.write, truncate                              FileNotWritten
// AppendScope.append                                      FileNotAppended
// WriteScope.sync, AppendScope.sync                       FileNotSynced
// ReadScope.close, WriteScope.close, AppendScope.close    FileNotClosed
// readWhole                                               WholeFileNotRead
// ```
//
// None of these families grows: a case added behind somebody's `when` is a new major version. A failure the system gave that no case of a
// family names is [FileFailure.Os] with its number, or [FileFailure.PlatformSaid] with the platform's words, so nothing is lost or guessed.
// The blocks (`read { }`, `write { }`, `append { }`, `replace { }`, `lock { }`) run the caller's own code with the file's, so they answer the
// wide `Failure`.

/**
 * What opening a file, or taking its lock, can answer: nothing is at the path, or something is where it must not be, the system refuses this
 * process or the volume refuses changes, there is no room or no descriptor left, somebody else has the lock, the lane that runs the calls is
 * full, or this platform has no files.
 */
@ExperimentalIoApi
@OptIn(ProtocolAuthor::class)
sealed interface FileNotOpened : FileFailure

/**
 * What `metadata` and `listEach` can answer: the path is not there or is the wrong kind, the system refuses this process (or, for a listing,
 * has no descriptor left to read the directory with), the lane is full, or this platform has no files. Nothing was changed.
 */
@ExperimentalIoApi
@OptIn(ProtocolAuthor::class)
sealed interface PathNotRead : FileFailure

/**
 * What `createDirectories`, `delete` and `move` can answer: the path is not there, is taken or is the wrong kind, a directory has entries,
 * a move would cross volumes, the system or the volume refuses the change, the volume has no room, the lane is full, or this platform has
 * no files. What the call did not finish it did not start: a directory that was made stays.
 */
@ExperimentalIoApi
@OptIn(ProtocolAuthor::class)
sealed interface PathNotChanged : FileFailure

/**
 * What `syncDirectory` can answer: the directory is not there or is no directory, the system refuses this process or has no descriptor to
 * open it with, its sync failed ([FileFailure.SyncFailed]), the volume keeps less than was asked ([FileFailure.NotDurable]), the lane is full,
 * or this platform has no way to sync a directory (Windows) or no files.
 */
@ExperimentalIoApi
@OptIn(ProtocolAuthor::class)
sealed interface DirectoryNotSynced : FileFailure

/**
 * What a read from an open file can answer: the file was closed, the lane is full, the system refuses the read, or it failed ([FileFailure.Os],
 * [FileFailure.PlatformSaid]). A read that hands over the bytes in place (`read(at, length) { }`) also says [FileFailure.EndOfFile] when it
 * began at or past the end and had nothing to hand over; `read(at, into)` says that with [ReadAt.End] instead, which is no failure.
 */
@ExperimentalIoApi
@OptIn(ProtocolAuthor::class)
sealed interface FileNotRead : FileFailure

/**
 * What a write or a cut of an open file can answer: the file was closed, a sync of it failed before (and every later write answers that same
 * failure, [FileFailure.SyncFailed]), the volume is full or takes no writes, the system refuses it, or the lane is full.
 */
@ExperimentalIoApi
@OptIn(ProtocolAuthor::class)
sealed interface FileNotWritten : FileFailure

/**
 * What an append can answer: what [FileNotWritten] says, and what an append does that a write does not. When some of its bytes landed and not
 * all of what was asked for was reached, [FileFailure.AppendFailed] says where they are; an append of nothing that asks for more durability than
 * the volume keeps is [FileFailure.NotDurable].
 */
@ExperimentalIoApi
@OptIn(ProtocolAuthor::class)
sealed interface FileNotAppended : FileFailure

/**
 * What a sync of an open file can answer: the file was closed, the lane is full, the sync failed ([FileFailure.SyncFailed], final for this open
 * file), or the volume keeps less than was asked ([FileFailure.NotDurable], and the file goes on).
 */
@ExperimentalIoApi
@OptIn(ProtocolAuthor::class)
sealed interface FileNotSynced : FileFailure

/**
 * What the close of an open file can answer, which only the first close of a file can: a volume that stores later (a network one, shared
 * storage) says only now that it could not take what was written. The file is let go either way.
 */
@ExperimentalIoApi
@OptIn(ProtocolAuthor::class)
sealed interface FileNotClosed : FileFailure

/**
 * What `readWhole` can answer: the file could not be opened ([FileFailure.NotFound], [FileFailure.AccessDenied], [FileFailure.WrongKind], and
 * so on), or it is more than the caller allowed ([FileFailure.LargerThanAsked]). A read that fails half way answers its own failure and no buffer.
 */
@ExperimentalIoApi
@OptIn(ProtocolAuthor::class)
sealed interface WholeFileNotRead : FileFailure
