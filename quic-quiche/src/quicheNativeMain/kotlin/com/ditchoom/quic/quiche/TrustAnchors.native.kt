@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.quic.quiche.core.edge.nullTerminated
import kotlinx.cinterop.ExperimentalForeignApi

/** Loads the PEM file at [path] as anchors; quiche's return code, 0 on success. */
internal fun loadAnchorFile(
    api: QuicheApi,
    config: QuicheConfig,
    path: String,
    bufferFactory: BufferFactory,
): Int = withNativePath(path, bufferFactory) { api.configLoadVerifyLocationsFromFile(config, it) } ?: NOT_READ

/** Loads the hashed certificate directory at [path] as anchors; quiche's return code, 0 on success. */
internal fun loadAnchorDirectory(
    api: QuicheApi,
    config: QuicheConfig,
    path: String,
    bufferFactory: BufferFactory,
): Int = withNativePath(path, bufferFactory) { api.configLoadVerifyLocationsFromDirectory(config, it) } ?: NOT_READ

/** Hands [use] the native address of [path] as a NUL-terminated string; null when [bufferFactory] has no native memory. */
private inline fun withNativePath(
    path: String,
    bufferFactory: BufferFactory,
    use: (Long) -> Int,
): Int? {
    val name = nullTerminated(path, bufferFactory)
    val result =
        when (val access = name.nativeMemoryAccess) {
            null -> null
            else -> use(access.nativeAddress.toLong())
        }
    name.freeNativeMemory()
    return result
}

/** quiche was never asked: the file was not written, or its name has no native memory. quiche has no such code. */
private const val NOT_READ = 1
