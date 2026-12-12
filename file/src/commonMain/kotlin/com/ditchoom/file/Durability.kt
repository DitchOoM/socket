package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi

/**
 * How far bytes must be on the way to storage before a call answers. A portable `fsync` would mean different things on
 * different systems (on Apple it does not flush the drive's cache), so the choice is named by what it promises.
 */
@ExperimentalIoApi
enum class Durability {
    /** The system has the bytes (the page cache). A crash of the process loses nothing; a power loss may lose them. */
    None,

    /**
     * Bytes written before this reach storage before any written after it, though none is yet promised to be there when it
     * answers: what a log that is replayed after a crash needs. Linux `fdatasync`; Apple `F_BARRIERFSYNC`.
     */
    Ordered,

    /** The bytes are on stable storage when it answers, a power loss included. Linux `fsync`; Apple `F_FULLFSYNC`. The slowest. */
    Flushed,
}
