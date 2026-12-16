@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.sansio

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.posix.EINTR
import platform.posix.O_CLOEXEC
import platform.posix.O_RDONLY
import platform.posix.errno
import platform.posix.open
import platform.posix.read

/**
 * `/dev/urandom`, read with `read(2)` on one descriptor opened once (the Kotlin/Native x64 sysroot is glibc 2.19, which declares no
 * `getrandom`). A `read` on a shared descriptor is atomic per call, so concurrent draws never share bytes.
 */
internal actual class SystemEntropy private actual constructor() {
    private val descriptor: Int = openUrandom()

    actual fun nextInt(): Int =
        memScoped {
            val drawn = alloc<IntVar>()
            val wanted = sizeOf<IntVar>()
            var have = 0L
            while (have < wanted) {
                val n = read(descriptor, drawn.ptr.reinterpret<ByteVar>() + have, (wanted - have).convert())
                when {
                    n > 0 -> have += n
                    n == 0L -> throw EntropyUnavailable()
                    errno != EINTR -> throw EntropyUnavailable()
                }
            }
            drawn.value
        }

    private fun openUrandom(): Int {
        val fd = open("/dev/urandom", O_RDONLY or O_CLOEXEC)
        if (fd < 0) throw EntropyUnavailable()
        return fd
    }

    actual companion object {
        actual val shared: SystemEntropy = SystemEntropy()
    }
}
