package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.quiche.core.testing.nativeBytes
import kotlin.test.Test
import kotlin.test.assertEquals

/** A datagram is the server's word only when no packet in it could have been written by somebody who saw the client's first one. */
class DatagramWriterTests {
    @Test
    fun onlyPacketsUnderKeysOfTheHandshakeAreItsPeers() {
        assertEquals(DatagramWriter.TheHandshakesPeer, writerOf(SHORT))
        for (width in 0..3) {
            assertEquals(DatagramWriter.TheHandshakesPeer, writerOf(long(HANDSHAKE, width)), "a length of ${1 shl width} bytes")
            assertEquals(DatagramWriter.TheHandshakesPeer, writerOf(long(HANDSHAKE, width) + SHORT))
            assertEquals(DatagramWriter.TheHandshakesPeer, writerOf(long(HANDSHAKE, width) + long(HANDSHAKE, 1) + SHORT))
        }
    }

    @Test
    fun anInitialAnywhereMakesItAnybodys() {
        assertEquals(DatagramWriter.Anybody, writerOf(long(INITIAL, 1)))
        assertEquals(DatagramWriter.Anybody, writerOf(long(INITIAL, 1) + long(HANDSHAKE, 1) + SHORT))
        for (width in 0..3) assertEquals(DatagramWriter.Anybody, writerOf(long(HANDSHAKE, width) + long(INITIAL, 1)))
        assertEquals(DatagramWriter.Anybody, writerOf(long(HANDSHAKE, 1) + long(HANDSHAKE, 1) + long(INITIAL, 1)))
    }

    @Test
    fun whatIsNotAHandshakePacketOfVersionOneIsAnybodys() {
        for (type in listOf(ZERO_RTT, RETRY)) assertEquals(DatagramWriter.Anybody, writerOf(long(type, 1)), "type $type")
        assertEquals(DatagramWriter.Anybody, writerOf(long(HANDSHAKE, 1, version = 2)))
        assertEquals(DatagramWriter.Anybody, writerOf(long(HANDSHAKE, 1, version = 0)))
    }

    /** Every cut of a long packet's datagram, and a packet that says it is longer than what came. */
    @Test
    fun headersThatDoNotAddUpAreAnybodys() {
        for (width in 0..3) {
            val whole = long(HANDSHAKE, width)
            for (length in 1 until whole.size) {
                assertEquals(DatagramWriter.Anybody, writerOf(whole.copyOf(length)), "$length of ${whole.size} bytes")
            }
        }
        val huge = long(HANDSHAKE, 3).also { for (at in LENGTH_AT until LENGTH_AT + 8) it[at] = 0xFF.toByte() }
        assertEquals(DatagramWriter.Anybody, writerOf(huge))
    }

    private fun writerOf(datagram: ByteArray): DatagramWriter {
        val native = nativeBytes(datagram.size)
        for (at in datagram.indices) native.putByte(at, datagram[at])
        return writerOf(native, datagram.size)
    }

    /** A long-header packet of [type] with ids of 3 and 2 bytes and [PAYLOAD] bytes behind a length of 2 to the power of [width] bytes. */
    private fun long(
        type: Int,
        width: Int,
        version: Int = 1,
    ): ByteArray {
        val length = ByteArray(1 shl width).also { it[it.size - 1] = PAYLOAD.toByte() }
        length[0] = (length[0].toInt() or (width shl 6)).toByte()
        val header = byteArrayOf((0xC0 or (type shl 4)).toByte(), 0, 0, 0, version.toByte(), 3, 1, 2, 3, 2, 4, 5)
        return header + length + ByteArray(PAYLOAD) { 0x55 }
    }

    private companion object {
        const val INITIAL = 0
        const val ZERO_RTT = 1
        const val HANDSHAKE = 2
        const val RETRY = 3
        const val PAYLOAD = 20

        /** Where the length field of [long] begins. */
        const val LENGTH_AT = 12
        val SHORT = ByteArray(30) { 0x41 }
    }
}
