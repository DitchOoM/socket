package com.ditchoom.http.h1

import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.h1.testkit.LoggedResponse
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.testkit.EventLog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A request head larger than the room a link's output lends goes out whole. */
class ClientLargeHeadTest {
    @Test
    fun aHeadLargerThanTheOutputsRoomGoesOut() {
        val large = "v".repeat(20_000)
        val client = H1Client(H1Settings.Default, testMemory)
        client.send(requestHead(Method.Get, "/", "Host" to "h", "x-large" to large), MessageContent.None, LoggedResponse(EventLog()))
        val out = RoomOutlet()
        val wire = StringBuilder()
        repeat(3) {
            assertTrue(client.onFlush(out, Nanos(0)) != Next.Reoffer)
            wire.append(out.written())
        }
        assertEquals("GET / HTTP/1.1\r\nhost: h\r\nx-large: $large\r\n\r\n", wire.toString())
    }
}
