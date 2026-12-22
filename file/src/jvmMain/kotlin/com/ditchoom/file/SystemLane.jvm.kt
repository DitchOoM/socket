package com.ditchoom.file

/** Threads of its own: `Dispatchers.IO` is no faster on a desktop or server, and a program's thread dump names these. */
internal actual fun newSystemLane(): FileLane = newJvmLane()
