package com.ditchoom.http.h1

import com.ditchoom.buffer.bytes
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.HttpLimit
import com.ditchoom.http.Method
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LimitsTest {
    private fun requestOf(bytes: Int): String {
        val start = "GET / HTTP/1.1\r\nHost: h\r\nX: "
        return start + "a".repeat(bytes - start.length - 4) + "\r\n\r\n"
    }

    @Test
    fun aHeadOfExactlyTheBoundIsReadAndOneByteMoreIsRefused() {
        val limits = HeadLimits.Default.withMaxHeadBytes(256.bytes)
        assertTrue(feedRequest(bytes(requestOf(256)), intArrayOf(), limits).startsWith("REQ GET / HTTP/1.1"))
        val over = bytes(requestOf(257))
        assertEquals("OVER ${HttpLimit.HeadBytes} 256", feedRequest(over, intArrayOf(), limits))
        assertSameAtEveryCut(over) { d, cuts -> feedRequest(d, cuts, limits) }
    }

    @Test
    fun anUnendedHeadIsRefusedOnceItReachesTheBoundWithoutWaitingForMore() {
        val limits = HeadLimits.Default.withMaxHeadBytes(64.bytes)
        val endless = bytes("GET / HTTP/1.1\r\nHost: h\r\nX: " + "a".repeat(100))
        assertEquals("OVER ${HttpLimit.HeadBytes} 64 @cut", feedRequest(endless, intArrayOf(64), limits))
        assertEquals("MORE", feedRequest(endless.copyOf(63), intArrayOf(), limits))
    }

    @Test
    fun theFieldCountIsBounded() {
        val limits = HeadLimits.Default.withMaxFields(3)
        val three = bytes("GET / HTTP/1.1\r\nHost: h\r\nA: 1\r\nB: 2\r\n\r\n")
        assertTrue(feedRequest(three, intArrayOf(), limits).startsWith("REQ"))
        val four = bytes("GET / HTTP/1.1\r\nHost: h\r\nA: 1\r\nB: 2\r\nC: 3\r\n\r\n")
        assertEquals("OVER ${HttpLimit.FieldCount} 3", feedRequest(four, intArrayOf(), limits))
        assertEquals(
            "OVER ${HttpLimit.FieldCount} 3",
            feedResponse(bytes("HTTP/1.1 200 OK\r\nA: 1\r\nB: 2\r\nC: 3\r\nD: 4\r\n\r\n"), intArrayOf(), Method.Get, limits),
        )
    }

    @Test
    fun aServerAnswers431ForAnOversizedHeadAndTheRuleStatusForAViolation() {
        val small = HeadLimits.Default.withMaxHeadBytes(32.bytes)
        val answers =
            listOf(
                small to "GET / HTTP/1.1\r\nHost: h\r\nX: aaaaaaaaaaaa\r\n\r\n",
                HeadLimits.Default to "GET / HTTP/1.1\r\n\r\n",
                HeadLimits.Default to "GET / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: gzip, chunked\r\n\r\n",
            ).map { (limits, text) -> RequestParser(limits).parse(offer(bytes(text)), { 0 }, { 0 }, { answerFor(it).code }) }
        assertEquals(listOf(431, 400, 501), answers)
    }
}
