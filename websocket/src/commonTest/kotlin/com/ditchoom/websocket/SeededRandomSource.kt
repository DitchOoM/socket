package com.ditchoom.websocket

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.RandomSource
import kotlin.random.Random

/** A [RandomSource] with fixed values, for a test that must draw the same masking keys on every run; production code cannot make one. */
@OptIn(InternalSansIoApi::class)
internal class SeededRandomSource(
    seed: Int,
) : RandomSource {
    private val random = Random(seed)

    override fun nextInt(): Int = random.nextInt()

    override fun fill(buffer: WriteBuffer) {
        repeat(buffer.remaining()) { buffer.writeByte(random.nextInt().toByte()) }
    }
}
