package com.ditchoom.websocket

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A protocol over WebSocket is stacking, not a client of its own: the protocol's machine runs in a plain [Session] on
 * `WebSocket.over(transport, request)`, and its `Mark.EndOfMessage` cuts are the message boundaries (here as MQTT
 * would use it: subprotocol `mqtt`, [WsBoundary.AtMark]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StackingTest {
    private class One(
        private val machine: Machine,
    ) : MachineFactory {
        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = machine

        override fun verdict(end: Failure): Failure = end
    }

    @Test
    fun aProtocolMachineRunsOverTheCarrierWithMessageBoundaries() =
        runTest(UnconfinedTestDispatcher()) {
            val transport = VirtualTransport(VirtualClock())
            val above = Recorder()
            val session = Session(One(above), Limits.Default, Reconnect.Never)
            val request = WsRequest("broker.example.com", "/mqtt").withSubprotocol(Subprotocol.Mqtt).withBoundary(WsBoundary.AtMark)
            val run = launch { session.runOn(WebSocket.over(transport, request)) }
            val h = transport.open()
            val req = h.written()
            assertTrue("sec-websocket-protocol: mqtt" in req.lowercase(), req)
            h.feed(switching(req, "Sec-WebSocket-Protocol: mqtt\r\n"))
            h.room(1 shl 16)

            // One protocol packet written across two flushes: one message in two frames.
            above.sends += byteArrayOf(0x10, 0x05) to Mark.None
            h.flush()
            above.sends += byteArrayOf(1, 2, 3, 4, 5) to Mark.EndOfMessage
            h.flush()
            val frames = parseClientFrames(h.writtenBytes().toBytes())
            assertEquals(listOf(2 to false, 0 to true), frames.map { it.opcode to it.fin })
            assertContentEquals(byteArrayOf(0x10, 0x05, 1, 2, 3, 4, 5), frames.flatMap { it.payload.toList() }.toByteArray())

            // Inbound packets arrive one message each, marked.
            h.feed(serverFrame(2, byteArrayOf(0x20, 0x02, 0, 0)).buffer())
            assertEquals(listOf(4), above.messageBytes.map { it.size })

            above.finishOnFlush = true
            h.flush()
            assertEquals(8, parseClientFrames(h.writtenBytes().toBytes()).single().opcode)
            h.feed(serverFrame(8, closePayload(1000)).buffer())
            h.finish()
            run.join()
            val end = above.ends.single()
            assertTrue(end is End.WeClosed, "$end")
            assertEquals(WsCloseCode.Normal, end.code)
        }
}
