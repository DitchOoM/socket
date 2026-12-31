package com.ditchoom.http.h1.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.Method
import com.ditchoom.http.h1.H1Client
import com.ditchoom.http.h1.H1Settings
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.MachineHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The fixtures the suites stand on do what their names say, on the library's own client. */
class FixturesTest {
    @Test
    fun requestHeadKeepsTheFieldsInOrderAndLowercased() {
        val head = requestHead(Method.Get, "/x", "Host" to "h", "X-One" to "1")
        assertEquals(2, head.fields.size)
        assertEquals("host", head.fields.name(0).text)
        assertEquals("x-one", head.fields.name(1).text)
    }

    @Test
    fun scriptedContentFinishesOnceAllItsPiecesAreTaken() {
        val log = EventLog()
        val client = H1Client(H1Settings.Default, BufferFactory.managed())
        val body = ScriptedContent(listOf("ab", "cd"))
        client.send(requestHead(Method.Post, "/", "Host" to "h"), body, LoggedResponse(log))
        val h = MachineHarness(client)
        assertFalse(body.finished)
        h.room(Int.MAX_VALUE)
        assertTrue(body.finished)
        assertEquals("POST / HTTP/1.1\r\nhost: h\r\ntransfer-encoding: chunked\r\n\r\n2\r\nab\r\n2\r\ncd\r\n0\r\n\r\n", h.written())
    }
}
