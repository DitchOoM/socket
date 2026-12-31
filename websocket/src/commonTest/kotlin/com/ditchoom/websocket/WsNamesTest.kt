package com.ditchoom.websocket

import com.ditchoom.outcome.describe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a log line says of a WebSocket close code and of a rule the peer broke: names and words, not numbers to look up. */
class WsNamesTest {
    @Test
    fun theCodesOfIanaThatRfc6455LeavesOutHaveTheirNames() {
        assertEquals("ServiceRestart(0x3f4)", WsCloseCode.of(1012).describe())
        assertEquals("TryAgainLater(0x3f5)", WsCloseCode.of(1013).describe())
        assertEquals("BadGateway(0x3f6)", WsCloseCode.of(1014).describe())
        assertEquals("TlsHandshake(0x3f7)", WsCloseCode.of(1015).describe())
        assertEquals("Unauthorized(0xbb8)", WsCloseCode.of(3000).describe())
        assertEquals("Forbidden(0xbbb)", WsCloseCode.of(3003).describe())
        assertEquals("Timeout(0xbc0)", WsCloseCode.of(3008).describe())
    }

    @Test
    fun aCodeNobodyNamedIsStillItsKindAndItsNumber() {
        assertEquals("Registered", WsCloseCode.of(3500).name)
        assertEquals("Private", WsCloseCode.of(4000).name)
        assertEquals("Unrecognized", WsCloseCode.of(1004).name)
        assertEquals("Registered(3500)", WsCloseCode.of(3500).toString())
        assertEquals(3500, WsCloseCode.of(3500).raw)
    }

    @Test
    fun theStandardCodesKeepTheirNames() {
        for ((raw, name) in listOf(
            1000 to "Normal",
            1001 to "GoingAway",
            1002 to "ProtocolError",
            1007 to "InvalidPayload",
            1009 to "MessageTooBig",
        )) {
            assertEquals(name, WsCloseCode.of(raw).name)
        }
    }

    @Test
    fun theTextOfACorruptCompressedMessageSaysSoAndNamesTheFrame() {
        val text = WsViolation.InflateFailed.toString()
        assertTrue("corrupt data" in text, text)
        assertTrue("InvalidPayload(0x3ef)" in text, text)
        assertTrue("at=Data" in text, text)
        assertFalse("FrameKind(" in text, "the frame kind is a number nobody can look up: $text")
    }

    @Test
    fun everyRuleOfTheLedgerSaysInWordsWhatItIs() {
        for (rule in WsConformance.leaves) {
            val text = rule.toString()
            assertTrue(text.startsWith("Failure/End/Broke/Violated/WebSocket/"), text)
            assertFalse("FrameKind(" in text, text)
            assertTrue(text.substringAfter("): ").length > 10, "no words after the structure: $text")
        }
    }
}
