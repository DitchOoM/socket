package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi

/**
 * How far bytes must be on the way to storage before a call answers. A portable `fsync` would mean different things on
 * different systems (on Apple it does not flush the drive's cache), so the choice is named by what it promises. What each engine
 * calls for it, which is never less than the promise and sometimes more:
 *
 * | | [Ordered] | [OnDisk] |
 * |---|---|---|
 * | Apple native | `F_BARRIERFSYNC` (where a volume has none, `F_FULLFSYNC`) | `F_FULLFSYNC` |
 * | JVM and Node on a Mac | `F_FULLFSYNC`: the same call and the same price as [OnDisk] | `F_FULLFSYNC` |
 * | Linux native, JVM and Node on Linux, Android | `fdatasync`: waits for the drive, so as strong as [OnDisk] for the bytes | `fsync` |
 * | a directory ([FileSystem.syncDirectory]) on Linux and Android | `fsync` | `fsync` |
 *
 * A sync answers the level it reached, which is the one asked for or a stronger one. Where a volume keeps less than was asked for (some network
 * volumes on Apple keep neither level, and the bytes are handed over with a plain `fsync`), every call that takes a durability fails with
 * [FileFailure.NotDurable], which has the level that was reached. On a Mac the JDK and Node make that fallback without
 * telling, so there a sync claims a level only on a volume known to keep it. The JDK makes it only where the volume lacks the call; Node makes
 * it whatever went wrong (libuv's `uv__fs_fsync`, seen with 1.53), so with Node on a Mac a drive that fails to flush is not told from one that did.
 * No level is better than a drive that says it has flushed when it has not.
 */
@ExperimentalIoApi
enum class Durability {
    /**
     * The system has the bytes (its page cache), nothing more is asked of it. They survive a crash of your program. A power cut or a crash of the whole
     * machine may lose them.
     */
    InSystem,

    /**
     * Bytes written before this reach the drive before any written after it. None is promised to be on the drive when the call answers. What a log
     * needs that is read again after a crash: it may lose its end, and it never has a hole in the middle.
     */
    Ordered,

    /** The bytes are on the drive when the call answers, and they survive a power cut. The slowest. */
    OnDisk,
}
