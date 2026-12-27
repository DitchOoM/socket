@file:OptIn(InternalSocketApi::class)

package com.ditchoom.webtransport

import com.ditchoom.transport.InternalSocketApi
import kotlin.test.Test
import kotlin.test.assertEquals

/** A close carries at most 1024 bytes of UTF-8 (draft section 6), cut between two characters. */
class WebTransportCloseReasonTests {
    @Test
    fun aReasonThatFitsIsWhole() {
        for (fits in listOf("", "bye", "a".repeat(1024), "\u00e9".repeat(512), "\u20ac".repeat(341), "\uD83D\uDE00".repeat(256))) {
            assertEquals(fits, closeReasonOf(fits))
        }
    }

    @Test
    fun aLongerOneIsCutBetweenTwoCharacters() {
        assertEquals("a".repeat(1024), closeReasonOf("a".repeat(1025)))
        assertEquals("a" + "\u00e9".repeat(511), closeReasonOf("a" + "\u00e9".repeat(512)))
        assertEquals("\u20ac".repeat(341), closeReasonOf("\u20ac".repeat(342)))
        assertEquals("a" + "\uD83D\uDE00".repeat(255), closeReasonOf("a" + "\uD83D\uDE00".repeat(256)))
    }
}
