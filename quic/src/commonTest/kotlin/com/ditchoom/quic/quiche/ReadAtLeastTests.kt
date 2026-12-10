package com.ditchoom.quic.quiche

import com.ditchoom.quic.ReadAtLeast
import kotlin.test.Test
import kotlin.test.assertEquals

class ReadAtLeastTests {
    @Test
    fun aNeedIsHeldBetweenOneByteAndTheMost() {
        assertEquals(1, ReadAtLeast.Any.bytes)
        assertEquals(1, ReadAtLeast.of(0).bytes)
        assertEquals(1, ReadAtLeast.of(-5).bytes)
        assertEquals(9, ReadAtLeast.of(9).bytes)
        assertEquals(ReadAtLeast.MAX_BYTES, ReadAtLeast.of(Int.MAX_VALUE).bytes)
    }

    @Test
    fun moreThanWhatWasLeftIsOneByteMoreUntilTheMost() {
        assertEquals(1, ReadAtLeast.moreThan(0).bytes)
        assertEquals(4, ReadAtLeast.moreThan(3).bytes)
        assertEquals(ReadAtLeast.MAX_BYTES, ReadAtLeast.moreThan(ReadAtLeast.MAX_BYTES).bytes)
        assertEquals(ReadAtLeast.MAX_BYTES, ReadAtLeast.moreThan(Int.MAX_VALUE).bytes)
    }
}
