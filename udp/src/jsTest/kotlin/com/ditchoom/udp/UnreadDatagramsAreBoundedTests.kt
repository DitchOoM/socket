package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.khronos.webgl.Uint8Array
import kotlin.test.Test
import kotlin.test.assertEquals

/** Datagrams nobody receives wait up to the size of the socket's receive buffer, as in a kernel; those past it are dropped and counted. */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalDatagramApi::class, InternalIoApi::class)
class UnreadDatagramsAreBoundedTests {
    private val listeners = js("({})")
    private val channel = AnyPeerNodeDatagramChannel(fakeSocket())

    private fun fakeSocket(): DgramSocket {
        val fake = js("({})")
        fake.on = { event: String, listener: dynamic -> listeners[event] = listener }
        fake.removeAllListeners = { }
        fake.close = { _: dynamic -> }
        fake.unref = { }
        fake.getRecvBufferSize = { ROOM }
        fake.address = { js("({address: '127.0.0.1', port: 9, family: 'IPv4'})") }
        return fake.unsafeCast<DgramSocket>()
    }

    private fun arrives(size: Int) {
        val bytes = js("Buffer").from(Uint8Array(size))
        listeners["message"](bytes, js("({address: '127.0.0.1', port: 7, family: 'IPv4'})"))
    }

    @Test
    fun theOldestAreKeptAndARoomThatWasReadIsUsedAgain() =
        runTest {
            val got = ArrayList<Int>()

            fun received() {
                async { channel.receiveStep { got += it.payload.remaining } }
                runCurrent()
            }
            // Each counts its bytes and a charge of 768: the third one fills the room.
            repeat(5) { arrives(1_024 + it) }
            assertEquals(2L, channel.droppedUnread)
            repeat(2) { received() }
            arrives(7)
            repeat(2) { received() }
            assertEquals(listOf(1_024, 1_025, 1_026, 7), got)
            assertEquals(2L, channel.droppedUnread)
            channel.close()
        }

    @Test
    fun emptyDatagramsAreBoundedToo() =
        runTest {
            repeat(1_000) { arrives(0) }
            assertEquals(1_000L - 6L, channel.droppedUnread)
            channel.close()
        }

    private companion object {
        const val ROOM = 4_096
    }
}
