package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.stat
import kotlin.time.Instant

/** Makes what [fd], open at [path], holds [durability] durable; the level it reached, or why the system refused. */
internal expect fun syncDescriptor(
    fd: Int,
    durability: Durability,
    path: FilePath,
): Outcome<Durability, Failure>

/** Makes the entries of the directory [fd] has open at [path] [durability] durable; the level it reached, or why the system refused. */
internal expect fun syncDirectoryDescriptor(
    fd: Int,
    durability: Durability,
    path: FilePath,
): Outcome<Durability, Failure>

/**
 * Takes an exclusive lock of the file [fd] has open, for as long as it is open, without waiting; 0 or -1 with `errno` set
 * (`EAGAIN` when another has it).
 */
internal expect fun lockDescriptor(fd: Int): Int

/** When the file [st] describes was last modified. */
@OptIn(ExperimentalForeignApi::class)
internal expect fun modified(st: stat): Instant
