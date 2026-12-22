package com.ditchoom.file

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.stat

/** Makes what [fd] holds [durability] durable; 0 or -1 with `errno` set. */
internal expect fun syncDescriptor(
    fd: Int,
    durability: Durability,
): Int

/** When the file [st] describes was last modified, in whole seconds. */
@OptIn(ExperimentalForeignApi::class)
internal expect fun modifiedSeconds(st: stat): Long
