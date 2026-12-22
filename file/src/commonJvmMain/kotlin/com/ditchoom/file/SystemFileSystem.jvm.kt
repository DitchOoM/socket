package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi

private val system: FileSystem by lazy { FileSystem(JvmFileEngine(newSystemLane())) }

@ExperimentalIoApi
actual val FileSystem.Companion.System: FileSystem get() = system

/** The lane the process's [FileSystem.System] uses: at most `min(cores, 8)` calls at a time on threads that may wait, 256 running or queued. */
internal expect fun newSystemLane(): FileLane
