@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.PeerReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A peer's reason text is untrusted bytes: it decodes as UTF-8 where well-formed and U+FFFD where not, never throwing. */
class PeerReasonTests {
    private fun text(vararg octets: Int): String {
        val b = BufferFactory.managed().allocate((maxOf(1, octets.size)).bytes)
        for (o in octets) b.writeByte(o.toByte())
        b.resetForRead()
        return when (val reason = peerReasonOf(b)) {
            PeerReason.None -> ""
            is PeerReason.Text -> reason.text
        }
    }

    @Test
    fun wellFormedTextDecodesAsSent() {
        assertEquals("bye", text(0x62, 0x79, 0x65))
        assertEquals("é€😀", text(0xC3, 0xA9, 0xE2, 0x82, 0xAC, 0xF0, 0x9F, 0x98, 0x80))
        assertEquals("", text())
    }

    @Test
    fun eachMaximalBadSubpartIsOneReplacement() {
        // Unicode §3.9 table 3-8's examples: lone continuation, truncated sequences, overlong, surrogate, beyond U+10FFFF.
        assertEquals("�a", text(0x80, 0x61))
        assertEquals("�a", text(0xE2, 0x82, 0x61))
        assertEquals("��", text(0xC0, 0xAF))
        assertEquals("���", text(0xED, 0xA0, 0x80))
        assertEquals("����", text(0xF4, 0x90, 0x80, 0x80))
        assertEquals("�", text(0xF0, 0x9F, 0x98))
    }

    @Test
    fun aLongTextKeepsItsStartAndItsLengthAndTheBytesAreNotConsumed() {
        val b = BufferFactory.managed().allocate(1_000.bytes)
        repeat(1_000) { b.writeByte('x'.code.toByte()) }
        b.resetForRead()
        val reason = assertIs<PeerReason.Text>(peerReasonOf(b))
        assertEquals(PeerReason.MAX_CHARS, reason.text.length)
        assertEquals(1_000, reason.originalLength)
        assertEquals(1_000, b.remaining())
    }
}
