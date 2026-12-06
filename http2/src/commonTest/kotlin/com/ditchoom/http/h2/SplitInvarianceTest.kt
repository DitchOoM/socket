package com.ditchoom.http.h2

import kotlin.test.Test
import kotlin.test.assertEquals

/** What the application sees does not depend on how the server's bytes were cut into reads. */
class SplitInvarianceTest {
    private val streams =
        listOf(
            serverHello + headers(1, 0, status200, literal("a", "b")) + data(1, "hello") + headers(1, END_STREAM, literal("x", "y")),
            serverHello + frame(HEADERS, 0, 1, status200) + frame(CONTINUATION, END_HEADERS, 1, literal("c", "d")) +
                data(1, "!", END_STREAM),
            serverHello + frame(GOAWAY, 0, 0, int32(0) + int32(0) + ascii("bye")),
            serverHello + frame(RST_STREAM, 0, 1, int32(8)),
            serverHello + frame(PING, 0, 0, ByteArray(3)),
            serverHello + headers(1, 0, status200) + data(1, "abc"),
            settings(0x4 to 1L) + settingsAck + headers(1, END_STREAM, status200),
        )

    @Test
    fun wholeCutAndByteByByteAgree() {
        for ((i, s) in streams.withIndex()) {
            for (post in listOf(false, true)) {
                val whole = replay(s, intArrayOf(s.size), post)
                for (k in 1 until s.size) assertEquals(whole, replay(s, intArrayOf(k, s.size), post), "stream $i post=$post cut at $k")
                assertEquals(whole, replay(s, IntArray(s.size) { it + 1 }, post), "stream $i post=$post byte by byte")
            }
        }
    }
}
