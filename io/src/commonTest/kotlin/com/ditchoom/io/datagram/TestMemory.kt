package com.ditchoom.io.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.sansio.testkit.LiveBuffers

/** The memory one test takes: [releaseAll] gives back what is still out, once each. wasm's linear memory is not garbage collected. */
internal class TestMemory private constructor(
    private val counted: LiveBuffers,
) : BufferFactory by counted {
    constructor() : this(LiveBuffers(BufferFactory.Default))

    private val taken = mutableListOf<PlatformBuffer>()

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer = counted.allocate(size, byteOrder).also { taken += it }

    fun releaseAll() {
        taken.forEach { it.freeNativeMemory() }
        taken.clear()
        counted.assertNoneLive()
    }
}
