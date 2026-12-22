package com.ditchoom.file

/** XNU has no read that answers only what is in memory, so every read may wait for the disk and goes to the lane. */
internal actual fun readsOf(handle: PosixHandle): Reads = LaneReads(handle)
