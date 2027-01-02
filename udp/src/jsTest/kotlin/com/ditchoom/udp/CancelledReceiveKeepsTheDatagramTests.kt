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
import kotlin.test.assertTrue

/** A receive that is cancelled as a datagram wakes it leaves the datagram to the next one. The socket is a stand-in whose messages the test sends. */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalDatagramApi::class, InternalIoApi::class)
class CancelledReceiveKeepsTheDatagramTests {
    @Test
    fun theNextReceiveHasIt() =
        runTest {
            val listeners = js("({})")
            val fake = js("({})")
            fake.on = { event: String, listener: dynamic -> listeners[event] = listener }
            fake.removeAllListeners = { }
            fake.close = { _: dynamic -> }
            fake.unref = { }
            fake.getRecvBufferSize = { 65_536 }
            fake.address = { js("({address: '127.0.0.1', port: 9, family: 'IPv4'})") }
            val channel = AnyPeerNodeDatagramChannel(fake.unsafeCast<DgramSocket>())
            val got = ArrayList<Int>()

            fun receiving() = async { channel.receiveStep { got += it.payload.remaining } }

            fun arrives(size: Int) {
                val bytes = js("Buffer").from(Uint8Array(size))
                listeners["message"](bytes, js("({address: '127.0.0.1', port: 7, family: 'IPv4'})"))
            }

            val first = receiving()
            runCurrent()
            arrives(1)
            arrives(2)
            first.cancel()
            runCurrent()
            // One receiver at a time, as a channel's contract says.
            repeat(2) {
                receiving()
                runCurrent()
            }
            assertEquals(listOf(1, 2), got, "a datagram was lost with the receive that was cancelled")
            val last = receiving()
            runCurrent()
            channel.close()
            runCurrent()
            assertTrue(last.isCompleted, "a receive sleeps after the close")
        }
}
