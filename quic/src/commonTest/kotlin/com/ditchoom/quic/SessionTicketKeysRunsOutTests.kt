package com.ditchoom.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.quic.session.QuicSessionTicketKeys
import kotlin.test.Test
import kotlin.test.assertEquals

class SessionTicketKeysRunsOutTests {
    /** The key copies its material: the caller's pooled buffer goes back once the caller frees it, the key pins no run. */
    @Test
    fun keyMaterialInAPooledBufferIsNotPinnedByTheKey() {
        val pool = BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 8, defaultBufferSize = 64.bytes, factory = BufferFactory.Default)
        val material = pool.allocate(QuicSessionTicketKeys.Shared.KEY_BYTES.bytes)
        repeat(QuicSessionTicketKeys.Shared.KEY_BYTES) { material.writeByte(it.toByte()) }
        material.resetForRead()
        QuicSessionTicketKeys.Shared(material)
        material.freeNativeMemory()
        val stats = pool.stats()
        assertEquals(0L, stats.poolMisses - stats.currentPoolSize, "the key left the caller's run out of the pool")
    }
}
