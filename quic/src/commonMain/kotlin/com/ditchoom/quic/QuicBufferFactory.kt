package com.ditchoom.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.stagedIfManaged

/**
 * QUIC's I/O memory is [BufferPool.io]: native, page-aligned runs of 64 KiB carved from 1 MiB slabs, owned by the pool
 * (never the garbage collector). Every backend hands buffer addresses straight to native code, so the read and write
 * hot paths need native memory. A buffer from it is the caller's: `freeNativeMemory()`, from any thread, returns its
 * run to the pool; one never freed is not reclaimed, so free what you take. A request is answered with at least a
 * run's capacity (64 KiB), and the bytes are not zeroed: wipe a secret before freeing it. Compose your own factory
 * (`TransportConfig.Default.withBufferFactory(factory)`) to count or bound allocations.
 *
 * The factory a QUIC connection allocates from: the injected one when it is native-memory-backed, and a [StagedMemory][com.ditchoom.transport.StagedMemory]
 * over it when it is managed. A managed factory used to fail at setup (`requireNativeMemory`); it works now, with the copy at the
 * boundary counted and told to the observer, because a user's pool should cover every transport.
 */
@InternalQuicApi fun TransportConfig.quicBufferFactory(): BufferFactory = bufferFactory.stagedIfManaged()
