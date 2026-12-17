@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.posix.F_SETFL
import platform.posix.O_NONBLOCK
import platform.posix.close
import platform.posix.fcntl
import platform.posix.pipe
import platform.posix.write

actual class TestPipe actual constructor() {
    private val readEnd: Int
    private val writeEnd: Int

    init {
        val ends = IntArray(2)
        val made = ends.usePinned { pipe(it.addressOf(0)) }
        check(made == 0) { "pipe failed" }
        readEnd = ends[0]
        writeEnd = ends[1]
        check(fcntl(readEnd, F_SETFL, O_NONBLOCK) == 0)
    }

    actual val source: SocketRef = socketRefOf { PollHandle.Descriptor(readEnd) }

    actual fun write() {
        val one = byteArrayOf(1)
        one.usePinned { write(writeEnd, it.addressOf(0), 1.convert()) }
    }

    actual fun close() {
        close(readEnd)
        close(writeEnd)
    }
}
