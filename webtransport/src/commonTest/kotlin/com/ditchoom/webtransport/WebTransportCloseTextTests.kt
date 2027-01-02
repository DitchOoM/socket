package com.ditchoom.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.TextRefused
import com.ditchoom.outcome.getOrElse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

@OptIn(ExperimentalIoApi::class)
class WebTransportCloseTextTests {
    private val most = WebTransportCloseText.MOST_BYTES

    private fun made(text: String): WebTransportCloseText = WebTransportCloseText.of(text).getOrElse { error("refused: $it") }

    private fun refusal(text: String): TextRefused = WebTransportCloseText.of(text).fold({ error("a text was made: ${it.text()}") }, { it })

    private fun bufferOf(vararg utf8: Int): ReadBuffer {
        val buffer = BufferFactory.Default.allocate(utf8.size.bytes)
        for (b in utf8) buffer.writeByte(b.toByte())
        buffer.resetForRead()
        return buffer
    }

    @Test
    fun aTextExactlyAtTheLimitIsMade() {
        val text = made("a".repeat(most))
        assertEquals(most, text.size)
        assertEquals("a".repeat(most), text.text())
    }

    @Test
    fun aTextOneByteOverTheLimitIsRefusedWithItsSize() {
        val refused = assertIs<TextRefused.TooLong>(refusal("a".repeat(most + 1)))
        assertEquals(most + 1, refused.bytes)
        assertEquals(most, refused.most)
    }

    @Test
    fun theLimitCountsBytesNotCharacters() {
        assertEquals(most, made("\u00e9".repeat(most / 2)).size)
        assertEquals(most + 1, assertIs<TextRefused.TooLong>(refusal("\u00e9".repeat(most / 2) + "a")).bytes)
    }

    @Test
    fun noTextIsRefusedAsEmpty() {
        assertIs<TextRefused.Empty>(refusal(""))
    }

    @Test
    fun halfACharacterInAStringIsMalformedWhereItStarts() {
        assertEquals(1, assertIs<TextRefused.Malformed>(refusal("a" + Char(0xD83D))).at)
        assertEquals(1, assertIs<TextRefused.Malformed>(refusal("a" + Char(0xDE00) + "b")).at)
        assertEquals("\uD83D\uDE00", made("\uD83D\uDE00").text())
    }

    @Test
    fun cuttingNeverEndsInsideATwoByteCharacter() = cutsBetweenCharacters("\u00e9", 2)

    @Test
    fun cuttingNeverEndsInsideAThreeByteCharacter() = cutsBetweenCharacters("\u20ac", 3)

    @Test
    fun cuttingNeverEndsInsideAFourByteCharacter() = cutsBetweenCharacters("\uD83D\uDE00", 4)

    /** A message of [char] after one ASCII byte is cut where the limit falls inside one: the text keeps the whole characters before it. */
    private fun cutsBetweenCharacters(
        char: String,
        width: Int,
    ) {
        val whole = (most - 1) / width
        val message = "a" + char.repeat(whole + 5)
        val cut = WebTransportCloseText.cut(message).getOrElse { error("refused: $it") }
        assertEquals("a" + char.repeat(whole), cut.text())
        assertEquals(1 + whole * width, cut.size)
        assertEquals(true, cut.size <= most)
    }

    @Test
    fun aCutOfATextThatFitsChangesNothing() {
        assertEquals("all of it", WebTransportCloseText.cut("all of it").getOrElse { error("refused: $it") }.text())
    }

    @Test
    fun aCutOfNothingIsRefusedAsEmpty() {
        assertIs<TextRefused.Empty>(WebTransportCloseText.cut("").fold({ error("made") }, { it }))
    }

    @Test
    fun bytesInABufferAreMadeWithoutMovingOrCopyingThem() {
        val buffer = bufferOf('h'.code, 'i'.code, 0xC3, 0xA9)
        val text = WebTransportCloseText.of(buffer).getOrElse { error("refused: $it") }
        assertEquals(4, text.size)
        assertEquals(0, buffer.position())
        assertEquals("hi\u00e9", text.text())
        assertEquals(0, buffer.position())
    }

    @Test
    fun bytesThatAreNotUtf8AreMalformedWhereTheyStart() {
        val refused = WebTransportCloseText.of(bufferOf('o'.code, 'k'.code, 0xC3, 0x28)).fold({ error("made") }, { it })
        assertEquals(2, assertIs<TextRefused.Malformed>(refused).at)
        // a character cut off by the end
        val cutOff = WebTransportCloseText.of(bufferOf('o'.code, 0xE2, 0x82)).fold({ error("made") }, { it })
        assertIs<TextRefused.Malformed>(cutOff)
    }

    @Test
    fun bytesOverTheLimitAreRefusedWithoutBeingRead() {
        val buffer = BufferFactory.Default.allocate((most + 1).bytes)
        repeat(most + 1) { buffer.writeByte('a'.code.toByte()) }
        buffer.resetForRead()
        assertEquals(most + 1, assertIs<TextRefused.TooLong>(WebTransportCloseText.of(buffer).fold({ error("made") }, { it })).bytes)
    }
}
