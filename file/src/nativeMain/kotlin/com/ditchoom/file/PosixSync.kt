package com.ditchoom.file

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.stat

/** Makes what [fd] holds [durability] durable; 0 or -1 with `errno` set. */
internal expect fun syncDescriptor(
    fd: Int,
    durability: Durability,
): Int

/** Makes the entries of the directory [fd] has open [durability] durable; 0 or -1 with `errno` set. */
internal expect fun syncDirectoryDescriptor(
    fd: Int,
    durability: Durability,
): Int

/**
 * Takes an exclusive lock of the file [fd] has open, for as long as it is open, without waiting; 0 or -1 with `errno` set
 * (`EAGAIN` when another has it).
 */
internal expect fun lockDescriptor(fd: Int): Int

/** When the file [st] describes was last modified, in whole seconds. */
@OptIn(ExperimentalForeignApi::class)
internal expect fun modifiedSeconds(st: stat): Long
