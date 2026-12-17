package com.ditchoom.transport

import com.ditchoom.buffer.bytes
import com.ditchoom.leakkit.leaked
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The default read chunk is 64 KiB on every platform: 16 KiB cut bulk reads to a quarter (12-07), and the owned
 * loop, which holds no buffer while idle, gains nothing from less.
 */
class ReadChunkDefaultTest {
    @Test
    fun theDefaultReadChunkIs64KiB() {
        assertEquals((64 * 1024).bytes, IoTuning.Default.readBufferSize)
        assertEquals(
            (64 * 1024).bytes,
            TransportConfig.Default
                .leaked()
                .io.readBufferSize,
        )
    }
}
