@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche.core.testing

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.toKString
import platform.posix.closedir
import platform.posix.fclose
import platform.posix.fgets
import platform.posix.fopen
import platform.posix.opendir
import platform.posix.readdir

/** Each entry of `/proc/self/task`, by its number and the name in its `comm`. */
internal actual fun processThreads(): List<ProcessThread> {
    val dir = opendir("/proc/self/task") ?: error("/proc/self/task did not open")
    val threads = ArrayList<ProcessThread>()
    try {
        while (true) {
            val entry = readdir(dir) ?: break
            val tid = entry.pointed.d_name.toKString()
            if (tid.startsWith(".")) continue
            threads += ProcessThread(tid.toULong(), commOf(tid))
        }
    } finally {
        closedir(dir)
    }
    return threads
}

/** The name of thread [tid], or nothing when it ended before its `comm` was read. */
private fun commOf(tid: String): String {
    val file = fopen("/proc/self/task/$tid/comm", "r") ?: return ""
    try {
        return memScoped {
            val line = allocArray<ByteVar>(NAME)
            if (fgets(line, NAME, file) == null) "" else line.toKString().trim()
        }
    } finally {
        fclose(file)
    }
}

private const val NAME = 64
