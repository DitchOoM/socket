package com.ditchoom.leakkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.transport.TransportConfig

/**
 * The leak kit is off: [leaked] answers the config unchanged. Build with `-PleakKit` to turn it on (the leak-kit block in the
 * root build.gradle.kts), which swaps this file for `withKit/.../LeakKit.kt`.
 */
fun TransportConfig.leaked(): TransportConfig = this

/** The memory a listener or a channel-lent connect is given in place of its default: the default, unchanged, with the kit off. */
fun leakedMemory(): BufferFactory = TransportConfig.Default.bufferFactory
