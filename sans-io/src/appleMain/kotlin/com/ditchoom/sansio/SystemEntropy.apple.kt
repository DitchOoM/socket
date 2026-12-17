@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.sansio

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.posix.arc4random_buf

/**
 * `arc4random_buf`, the system's CSPRNG. It is thread-safe, never blocks and cannot fail, so this source never throws
 * [EntropyUnavailableException], and it takes no lock a caller can see, so one instance serves every owner.
 */
@InternalSansIoApi
public actual class SystemEntropy private actual constructor() {
    public actual fun nextInt(): Int =
        memScoped {
            val drawn = alloc<IntVar>()
            arc4random_buf(drawn.ptr, sizeOf<IntVar>().convert())
            drawn.value
        }

    public actual fun nextLong(): Long =
        memScoped {
            val drawn = alloc<LongVar>()
            arc4random_buf(drawn.ptr, sizeOf<LongVar>().convert())
            drawn.value
        }

    public actual companion object {
        public actual val shared: SystemEntropy = SystemEntropy()

        public actual fun unshared(): SystemEntropy = shared
    }
}
