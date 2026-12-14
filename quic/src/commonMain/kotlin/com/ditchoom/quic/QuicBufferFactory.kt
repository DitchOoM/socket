package com.ditchoom.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.transport.TransportConfig

/**
 * Fail fast if [this] doesn't allocate native-memory buffers. Every QUIC backend hands buffer
 * *addresses* straight to native code — quiche over FFM/JNI/cinterop, and Network.framework for the
 * Apple client's UDP datagrams — so a
 * managed/heap factory ([BufferFactory.Default] / [BufferFactory.managed]) can't back QUIC I/O on
 * **any** platform, the JVM included: it would NPE deep in the binding on the first
 * `nativeMemoryAccess` dereference (cert/key load, recv buffers, sockaddrs, …). This turns that latent
 * crash into an explanatory error at connection/server setup. [BufferPool.io]/[deterministic] always pass.
 *
 * A custom [BufferFactory] says so by overriding [BufferFactory.allocatesNativeMemory]; the default is `false`.
 */
@InternalQuicApi fun BufferFactory.requireNativeMemory(): BufferFactory {
    require(allocatesNativeMemory) {
        "QUIC requires a native-memory BufferFactory: it hands buffer addresses to native code " +
            "(quiche and the platform UDP socket). BufferFactory.Default and BufferFactory.managed() allocate " +
            "on the heap and can't be used here — pass BufferPool.io (the default) or " +
            "BufferFactory.deterministic()."
    }
    return this
}

/**
 * QUIC's I/O memory is [BufferPool.io]: native, page-aligned runs of 64 KiB carved from 1 MiB slabs, owned by the pool
 * (never the garbage collector). Every backend hands buffer addresses straight to native code, so the read and write
 * hot paths need native memory. A buffer from it is the caller's: `freeNativeMemory()`, from any thread, returns its
 * run to the pool; one never freed is not reclaimed, so free what you take. A request is answered with at least a
 * run's capacity (64 KiB), and the bytes are not zeroed: wipe a secret before freeing it. Compose your own factory
 * (`TransportConfig.Default.withBufferFactory(factory)`) to count or bound allocations.
 *
 * Resolve the factory a QUIC connection should allocate from, and verify it is native-memory-backed.
 * A caller that left [TransportConfig.bufferFactory] at its default ([BufferFactory.Default]) gets
 * [BufferPool.io] — the native-memory factory QUIC needs. An explicit override is honored as-is but still
 * checked by [requireNativeMemory], so a heap factory fails with a clear message instead of a deep NPE.
 */
@InternalQuicApi fun TransportConfig.quicBufferFactory(): BufferFactory =
    (if (bufferFactory === BufferFactory.Default) TransportConfig.Default.bufferFactory else bufferFactory).requireNativeMemory()
