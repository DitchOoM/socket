package com.ditchoom.quic.quiche

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.ReadAtLeast
import kotlin.test.Test
import kotlin.test.assertEquals

class ReadAtLeastTests {
    @Test
    fun aNeedIsHeldBetweenOneByteAndTheMost() {
        assertEquals(1.bytes, ReadAtLeast.Any.bytes)
        assertEquals(1.bytes, ReadAtLeast.of(0.bytes).bytes)
        assertEquals(1.bytes, ReadAtLeast.of((-5).bytes).bytes)
        assertEquals(9.bytes, ReadAtLeast.of(9.bytes).bytes)
        assertEquals(ReadAtLeast.MAX_BYTES, ReadAtLeast.of(Int.MAX_VALUE.bytes).bytes)
    }

    @Test
    fun moreThanWhatWasLeftIsOneByteMoreUntilTheMost() {
        assertEquals(1.bytes, ReadAtLeast.moreThan(0).bytes)
        assertEquals(4.bytes, ReadAtLeast.moreThan(3).bytes)
        assertEquals(ReadAtLeast.MAX_BYTES, ReadAtLeast.moreThan(ReadAtLeast.MAX_BYTES.toIntClamped()).bytes)
        assertEquals(ReadAtLeast.MAX_BYTES, ReadAtLeast.moreThan(Int.MAX_VALUE).bytes)
    }
}
