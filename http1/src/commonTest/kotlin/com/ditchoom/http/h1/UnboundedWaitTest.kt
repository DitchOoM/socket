package com.ditchoom.http.h1

import com.ditchoom.http.Method
import com.ditchoom.http.h1.testkit.LoggedResponse
import com.ditchoom.http.h1.testkit.ScriptedContent
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

class UnboundedWaitTest {
    @Test
    fun anUnboundedContinueWaitHoldsTheContentUntil100() {
        val log = EventLog()
        val client = H1Client(H1Settings.Default.withContinueWait(Duration.INFINITE), testMemory)
        val h = MachineHarness(LoggedClient(client, log), VirtualClock().also { it.advance(1_000) }, 1 shl 20, 1 shl 20)
        val body = ScriptedContent(listOf("data"))
        client.send(
            requestHead(Method.Post, "/", "Host" to "h", "Content-Length" to "4", "Expect" to "100-continue"),
            body,
            LoggedResponse(log),
        )
        h.room(Int.MAX_VALUE)
        assertEquals(
            "POST / HTTP/1.1\r\nhost: h\r\ncontent-length: 4\r\nexpect: 100-continue\r\n\r\n",
            h.written(),
            "an unbounded wait sent the content without the 100",
        )
        h.advance(365.days.inWholeNanoseconds)
        assertEquals("", h.written())
        h.feed("HTTP/1.1 100 Continue\r\n\r\n")
        assertEquals("data", h.written())
    }
}
