package com.ditchoom.quic.quiche

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import kotlin.random.Random

/**
 * A connection id a test hands quiche itself: [QUIC_ISSUED_CONN_ID_LEN] bytes drawn from [random], ready to read.
 * The ids an endpoint issues come from its own entropy and take no source.
 */
internal fun testScid(
    factory: BufferFactory,
    random: Random,
): PlatformBuffer {
    val id = factory.allocate(QUIC_ISSUED_CONN_ID_LEN.bytes)
    id.writeLong(random.nextLong())
    id.writeLong(random.nextLong())
    id.resetForRead()
    return id
}
