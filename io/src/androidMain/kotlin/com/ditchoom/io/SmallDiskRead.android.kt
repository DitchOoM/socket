package com.ditchoom.io

import android.os.StrictMode

/**
 * A caller on the main thread must not trip StrictMode's disk-read detection (`/proc/self/limits` is a kernel file, a read
 * of a few hundred bytes that never waits on storage, but the detector cannot tell): the one small read is permitted,
 * and the thread's policy put back as it was.
 */
internal actual inline fun <T> withSmallDiskReadPermitted(block: () -> T): T {
    val before = StrictMode.allowThreadDiskReads()
    try {
        return block()
    } finally {
        StrictMode.setThreadPolicy(before)
    }
}
