package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi

/**
 * How far bytes must be on the way to storage before a call answers. A portable `fsync` would mean different things on
 * different systems (on Apple it does not flush the drive's cache), so the choice is named by what it promises. What each engine
 * calls for it, which is never less than the promise and sometimes more:
 *
 * | | [Ordered] | [Flushed] |
 * |---|---|---|
 * | Apple native | `F_BARRIERFSYNC` (where a volume has none, `F_FULLFSYNC`) | `F_FULLFSYNC` |
 * | JVM and Node on a Mac | `F_FULLFSYNC`: the same call and the same price as [Flushed] | `F_FULLFSYNC` |
 * | Linux native, JVM and Node on Linux, Android | `fdatasync`: waits for the drive, so as strong as [Flushed] for the bytes | `fsync` |
 * | a directory ([FileSystem.syncDirectory]) on Linux and Android | `fsync` | `fsync` |
 *
 * A sync answers the level it reached, which is the one asked for or a stronger one, or [None] on a volume that keeps neither (some
 * network volumes on Apple): the bytes were then handed over with a plain `fsync`. On a Mac the JDK and Node make that fallback without
 * telling, so there a sync claims a level only on a volume known to keep it. The JDK makes it only where the volume lacks the call; Node makes
 * it whatever went wrong (libuv's `uv__fs_fsync`, seen with 1.53), so with Node on a Mac a drive that fails to flush is not told from one that did. A call that takes a durability along and answers something
 * else (`append`, `replace`) fails, with [FileFeature.DurableSync] as the reason, rather than answer as if the level was reached.
 * No level is better than a drive that says it has flushed when it has not.
 */
@ExperimentalIoApi
enum class Durability {
    /** The system has the bytes (the page cache). A crash of the process loses nothing; a power loss may lose them. */
    None,

    /**
     * Bytes written before this reach storage before any written after it, though none is yet promised to be there when it
     * answers: what a log that is replayed after a crash needs.
     */
    Ordered,

    /** The bytes are on stable storage when it answers, a power loss included. The slowest. */
    Flushed,
}
