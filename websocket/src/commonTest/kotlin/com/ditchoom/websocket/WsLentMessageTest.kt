package com.ditchoom.websocket

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.readText
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A message's bytes are lent for its block: refused after it, whether the message came in one frame or was assembled. */
@OptIn(ExperimentalCoroutinesApi::class)
class WsLentMessageTest {
    private fun keptPast(vararg frames: ByteArray) =
        runTest(UnconfinedTestDispatcher()) {
            val transport = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, 1 shl 20)
            var kept: ReadBuffer = ReadBuffer.EMPTY_BUFFER
            var read = ""
            val run =
                async {
                    WebSocket.connect(transport, WsRequest("example.com", "/lent")) { ws ->
                        ws
                            .read {
                                kept = it.bytes
                                read = it.text()
                                assertEquals("hello", kept.readText(kept.remaining()))
                            }.let { }
                    }
                }
            val h = transport.open()
            try {
                h.feed(switching(h.written()))
                h.room(1 shl 20)
                for (frame in frames) h.feed(frame.buffer())
                assertEquals("hello", read)
                assertFailsWith<IllegalStateException> { kept[0] }
                assertFailsWith<IllegalStateException> { kept.remaining() }
            } finally {
                if (!h.isEnded) h.lose()
                run.cancel()
            }
        }

    @Test
    fun aMessageOfOneFrame() = keptPast(serverFrame(1, "hello".encodeToByteArray()))

    @Test
    fun aMessageOfManyFrames() = keptPast(serverFrame(1, "he".encodeToByteArray(), fin = false), serverFrame(0, "llo".encodeToByteArray()))
}
