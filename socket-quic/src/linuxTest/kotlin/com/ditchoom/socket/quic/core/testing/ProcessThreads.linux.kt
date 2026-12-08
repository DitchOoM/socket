@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.socket.quic.core.testing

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

/** Each entry of `/proc/self/task`, by the name in its `comm`. */
internal actual fun processThreads(): List<String> {
    val dir = opendir("/proc/self/task") ?: error("/proc/self/task did not open")
    val names = ArrayList<String>()
    try {
        while (true) {
            val entry = readdir(dir) ?: break
            val tid = entry.pointed.d_name.toKString()
            if (tid.startsWith(".")) continue
            names += commOf(tid)
        }
    } finally {
        closedir(dir)
    }
    return names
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
