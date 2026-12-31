package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Limits
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What an app sees when one coroutine reads while another closes: the scripted platform link of [PushTransportTest],
 * one thread, and the parking order forced by the dispatcher.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WsCloseWhileReadingTest {
    private class Link : PushLink {
        val closes = mutableListOf<Pair<Int, String>>()

        override var bufferedAmount: Long = 0

        override fun send(
            kind: WsKind,
            bytes: ReadBuffer,
        ) {}

        override fun close(
            code: Int,
            reason: String,
        ) {
            closes += code to reason
        }

        override fun closeWithoutCode() {}

        override fun drop() {}
    }

    private class Connector : PushConnector {
        val link = Link()
        lateinit var listener: PushListener

        override suspend fun open(listener: PushListener): PushOpen {
            this.listener = listener
            return PushOpen.Up(link)
        }
    }

    private val request = WsRequest("example.com", "/echo")
    private val sendable = { code: SendableCloseCode -> code.raw == 1000 || code.raw in 3000..4999 }

    private fun TestScope.client(connector: Connector) =
        WsClient(
            PushTransport(connector, request, WsCloseCode.Decoder, Limits.Default, BufferFactory.managed(), clock),
            request.closeWithin,
            Limits.Default,
            sendable,
        )

    @Test
    fun aReaderWaitingWhenWeCloseSeesTheEndAndSoDoesTheCloser() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = Connector()
            var read: Outcome<String, Failure>? = null
            var closed: End? = null
            client(connector).use { ws ->
                val reader = launch { read = ws.read { it.text() } }
                val closer = launch { closed = ws.closeEnd(SendableCloseCode.Normal, "done") }
                assertEquals(listOf(1000 to "done"), connector.link.closes)
                connector.listener.closed(1000, "done")
                assertTrue(closer.isCompleted, "close() never returned")
                assertTrue(reader.isCompleted, "the reader never woke: connect { } would not return")
            }
            assertIs<End.WeClosed>(closed)
            assertIs<End.WeClosed>(read?.fold({ null }, { it }))
        }

    @Test
    fun theReaderParkingAfterTheCloserSeesTheEndToo() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = Connector()
            var read: Outcome<String, Failure>? = null
            client(connector).use { ws ->
                val closer = launch { ws.closeEnd(SendableCloseCode.Normal, "") }
                val reader = launch { read = ws.read { it.text() } }
                connector.listener.closed(1000, "")
                assertTrue(closer.isCompleted && reader.isCompleted, "closer ${closer.isCompleted} reader ${reader.isCompleted}")
            }
            assertIs<End.WeClosed>(read?.fold({ null }, { it }))
        }

    @Test
    fun theLinkFailingWhileBothWaitEndsBoth() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = Connector()
            client(connector).use { ws ->
                val reader = launch { ws.read { it.text() } }
                val closer = launch { ws.closeEnd(SendableCloseCode.Normal, "") }
                connector.listener.closed(1006, "")
                assertTrue(closer.isCompleted && reader.isCompleted, "closer ${closer.isCompleted} reader ${reader.isCompleted}")
            }
        }

    @Test
    fun thePeerClosingAtTheSameMomentEndsBoth() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = Connector()
            var closed: End? = null
            client(connector).use { ws ->
                val reader = launch { ws.read { it.text() } }
                connector.listener.closed(4001, "bye")
                val closer = launch { closed = ws.closeEnd(SendableCloseCode.Normal, "") }
                assertTrue(closer.isCompleted && reader.isCompleted)
            }
            assertIs<End.PeerClosed>(closed)
        }

    @Test
    fun aCancelledReaderLeavesTheCloserItsEnd() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = Connector()
            client(connector).use { ws ->
                val reader = launch { ws.read { it.text() } }
                val closer = launch { ws.closeEnd(SendableCloseCode.Normal, "") }
                reader.cancel()
                connector.listener.closed(1000, "")
                assertTrue(closer.isCompleted, "close() never returned")
            }
        }

    @Test
    fun aCancelledCloseLeavesTheReaderItsEnd() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = Connector()
            client(connector).use { ws ->
                val reader = launch { ws.read { it.text() } }
                val closer = launch { ws.closeEnd(SendableCloseCode.Normal, "") }
                closer.cancel()
                connector.listener.closed(1000, "")
                assertTrue(reader.isCompleted, "the reader never woke")
            }
        }

    @Test
    fun twoClosesBothReturn() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = Connector()
            client(connector).use { ws ->
                val first = launch { ws.closeEnd(SendableCloseCode.Normal, "a") }
                val second = launch { ws.closeEnd(SendableCloseCode.Normal, "b") }
                connector.listener.closed(1000, "a")
                assertTrue(first.isCompleted && second.isCompleted, "first ${first.isCompleted} second ${second.isCompleted}")
            }
        }

    @Test
    fun anUnboundedCloseWaitKeepsWaitingForThePeer() =
        runTest(UnconfinedTestDispatcher()) {
            val connector = Connector()
            val patient = WsRequest("example.com", "/echo").withCloseWithin(kotlin.time.Duration.INFINITE)
            val transport = PushTransport(connector, patient, WsCloseCode.Decoder, Limits.Default, BufferFactory.managed(), clock)
            var closed: End? = null
            WsClient(transport, patient.closeWithin, Limits.Default, sendable).use { ws ->
                val closer = launch { closed = ws.closeEnd(SendableCloseCode.Normal, "") }
                assertTrue(!closer.isCompleted, "close() gave up at once: $closed")
                connector.listener.closed(1000, "")
                assertTrue(closer.isCompleted)
            }
            assertIs<End.WeClosed>(closed)
        }
}
