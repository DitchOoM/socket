package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig

/**
 * The memory a test's sockets take what they receive from: [from], tracked while the leak kit runs, so a buffer nobody gave back is
 * named when the test ends; [from] itself otherwise.
 */
internal fun datagramMemory(from: BufferFactory = defaultDatagramBufferFactory): BufferFactory =
    TransportConfig.Default
        .withBufferFactory(from)
        .leaked()
        .bufferFactory
