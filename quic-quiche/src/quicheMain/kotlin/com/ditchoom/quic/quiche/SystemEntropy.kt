package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.sansio.SystemEntropy

/**
 * A connection id for this endpoint to issue: [QUIC_ISSUED_CONN_ID_LEN] random bytes from [factory], ready to read.
 * The caller frees it.
 */
internal fun SystemEntropy.connectionId(factory: BufferFactory): PlatformBuffer {
    val id = factory.allocate(QUIC_ISSUED_CONN_ID_LEN.bytes)
    id.writeLong(nextLong())
    id.writeLong(nextLong())
    id.resetForRead()
    return id
}
