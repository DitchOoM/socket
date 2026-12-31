package com.ditchoom.http.h1

import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.Status
import com.ditchoom.http.h1.testkit.LoggedResponse
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.MachineHarness
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * RFC 9112 section 9.3: a `close` option closes the connection, whatever else the message's Connection lines say and in whatever order
 * they come. One table for the four heads a connection depends on: each way it is written, and each way it is read.
 */
class ConnectionLinesTest {
    private val asksToClose =
        listOf(
            listOf("close"),
            listOf("close", "keep-alive"),
            listOf("keep-alive", "close"),
            listOf("keep-alive", "close", "keep-alive"),
            listOf("close, keep-alive"),
            listOf("keep-alive, close"),
            listOf("Close", "x-hop", "Keep-Alive"),
        )

    private val keeps = listOf(emptyList(), listOf("keep-alive"), listOf("x-hop"), listOf("x-hop", "keep-alive"))

    private fun rows(): List<Pair<List<String>, Boolean>> = asksToClose.map { it to true } + keeps.map { it to false }

    private fun lines(values: List<String>) = values.map { "Connection" to it }.toTypedArray()

    private fun text(values: List<String>) = values.joinToString("") { "Connection: $it\r\n" }

    @Test
    fun aRequestWeWrite() {
        for ((values, closes) in rows()) {
            val client = H1Client(H1Settings.Default, testMemory)
            val h = MachineHarness(client)
            h.room(Int.MAX_VALUE)
            client.send(requestHead(Method.Get, "/", "Host" to "h", *lines(values)), MessageContent.None, LoggedResponse(EventLog()))
            h.flush()
            h.feed("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
            assertEquals(if (closes) Begun.Closed else Begun.Started, client.readiness(), "$values")
        }
    }

    @Test
    fun aResponseWeRead() {
        for ((values, closes) in rows()) {
            val client = H1Client(H1Settings.Default, testMemory)
            val h = MachineHarness(client)
            h.room(Int.MAX_VALUE)
            client.send(requestHead(Method.Get, "/", "Host" to "h"), MessageContent.None, LoggedResponse(EventLog()))
            h.flush()
            h.feed("HTTP/1.1 200 OK\r\n${text(values)}Content-Length: 0\r\n\r\n")
            assertEquals(if (closes) Begun.Closed else Begun.Started, client.readiness(), "$values")
        }
    }

    @Test
    fun aResponseWeWrite() {
        for ((values, closes) in rows()) {
            val rig = ServerRig()
            rig.h.feed("GET /1 HTTP/1.1\r\nHost: h\r\n\r\n")
            rig.server.respond(rig.requests.exchanges[0], responseHead(Status.Ok, *lines(values)), MessageContent.None)
            rig.h.flush()
            rig.h.feed("GET /2 HTTP/1.1\r\nHost: h\r\n\r\n")
            assertEquals(if (closes) 1 else 2, rig.requests.exchanges.size, "$values")
        }
    }

    @Test
    fun aRequestWeRead() {
        for ((values, closes) in rows()) {
            val rig = ServerRig(answer = answerWith("ok"))
            rig.h.feed("GET /1 HTTP/1.1\r\nHost: h\r\n${text(values)}\r\nGET /2 HTTP/1.1\r\nHost: h\r\n\r\n")
            assertEquals(if (closes) 1 else 2, rig.requests.exchanges.size, "$values")
        }
    }
}
