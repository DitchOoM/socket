package com.ditchoom.http.h1

import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.h1.testkit.LoggedResponse
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.MachineHarness
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The peer's end arriving in the same delivery as the switching head: the machine above gets every byte after the head,
 * in order, then the Finished mark, wherever the response is cut.
 */
class ClientSwitchFinishTest {
    /** What a machine above saw: every byte as hex, in order, with the peer's end marked where it came. */
    private class Seen : Machine {
        val text = StringBuilder()

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val b = input.bytes
            while (b.hasRemaining()) text.append((b.readByte().toInt() and 0xff).toString(16).padStart(2, '0'))
            if (mark == Mark.Finished) text.append("|Finished|")
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next = Next.Idle

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    private val upgrade = requestHead(Method.Get, "/chat", "Host" to "h", "Connection" to "Upgrade", "Upgrade" to "websocket")
    private val connect = requestHead(Method.Connect, "example.org:443", "Host" to "example.org:443")
    private val head101 = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n"
    private val head200 = "HTTP/1.1 200 Connection Established\r\n\r\n"

    /** [response] cut at [cut]; the delivery holding the end of it carries the peer's Finished mark. */
    private fun run(
        request: com.ditchoom.http.RequestHead,
        response: String,
        cut: Int,
    ): String {
        val log = EventLog()
        val seen = Seen()
        val client = H1Client(H1Settings.Default, testMemory)
        client.upgrade(request, MessageContent.None, LoggedResponse(log), seen)
        val h = MachineHarness(LoggedClient(client, log))
        h.room(Int.MAX_VALUE)
        val bytes = wire(response)
        if (cut > 0) {
            val first = bytes.slice()
            first.setLimit(cut)
            h.feed(first)
        }
        val rest = bytes.slice()
        rest.position(cut)
        h.feed(rest, Mark.Finished)
        if (!h.isEnded) h.flush()
        if (!h.isEnded) h.end(End.PeerFinished)
        h.assertNothingKept()
        return seen.text.toString()
    }

    private fun assertFinishFollowsBytes(
        request: com.ditchoom.http.RequestHead,
        head: String,
        after: String,
        afterHex: String,
    ) {
        val response = head + after
        val whole = run(request, response, 0)
        for (cut in 1 until response.length) assertEquals(whole, run(request, response, cut), "split at $cut of ${response.length}")
        assertEquals("$afterHex|Finished|", whole)
    }

    @Test
    fun anUpgradeAnswerAndTheEndInOneDeliveryReachTheMachineAbove() = assertFinishFollowsBytes(upgrade, head101, "", "")

    @Test
    fun anUpgradeAnswerThenBytesThenTheEndInOneDeliveryReachTheMachineAboveInOrder() =
        assertFinishFollowsBytes(upgrade, head101, "frame", "6672616d65")

    @Test
    fun aConnectAnswerAndTheEndInOneDeliveryReachTheMachineAbove() = assertFinishFollowsBytes(connect, head200, "", "")

    @Test
    fun aConnectAnswerThenBytesThenTheEndInOneDeliveryReachTheMachineAboveInOrder() =
        assertFinishFollowsBytes(connect, head200, "\u0016\u0003\u0001", "160301")
}
