package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class MaskTest {
    @Test
    fun masksLikeTheRfcAtEveryOffsetLengthAndByteOrder() {
        val mask = 0x37FA213D
        val maskBytes = byteArrayOf(0x37, 0xFA.toByte(), 0x21, 0x3D)
        for (srcOrder in listOf(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
            for (outOrder in listOf(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
                for (offset in 0..3) {
                    for (n in 0..37) {
                        val data = ByteArray(n) { (it * 13 + 5).toByte() }
                        val src = BufferFactory.managed().allocate((n + 3).bytes, srcOrder)
                        src.position(3)
                        src.writeBytes(data, 0, data.size)
                        src.position(3)
                        val out = BufferFactory.managed().allocate((n + 1).bytes, outOrder)
                        out.writeByte(9)
                        maskInto(out, src, mask, offset)
                        assertEquals(n + 3, src.position())
                        val expected = ByteArray(n) { (data[it].toInt() xor maskBytes[(offset + it) and 3].toInt()).toByte() }
                        out.position(1)
                        assertContentEquals(expected, ByteArray(n) { out.readByte() }, "src=$srcOrder out=$outOrder offset=$offset n=$n")
                        src.position(3)
                        assertContentEquals(data, ByteArray(n) { src.readByte() }, "source changed")
                    }
                }
            }
        }
    }
}
