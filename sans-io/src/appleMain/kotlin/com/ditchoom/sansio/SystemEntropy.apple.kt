@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.sansio

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.posix.arc4random_buf

/** `arc4random_buf`, the system's CSPRNG: thread-safe, never blocks and cannot fail. */
internal actual class SystemEntropy private actual constructor() {
    actual fun nextInt(): Int =
        memScoped {
            val drawn = alloc<IntVar>()
            arc4random_buf(drawn.ptr, sizeOf<IntVar>().convert())
            drawn.value
        }

    actual companion object {
        actual val shared: SystemEntropy = SystemEntropy()
    }
}
