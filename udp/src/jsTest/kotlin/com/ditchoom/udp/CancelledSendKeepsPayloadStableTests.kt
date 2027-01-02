package com.ditchoom.udp

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * `dgram.send` keeps the message when the socket cannot send inline (EAGAIN), and Node reads it again
 * when the socket drains. A send never waits, so it cannot hold the caller's buffer that long: the
 * message Node holds must be its own copy, and the caller may reuse the payload the moment `send`
 * returns.
 *
 * Whether the kernel pushes back cannot be forced from a test, so the socket here is a stand-in that
 * does what Node does in that case: it keeps the message and calls the send callback later.
 */
@OptIn(DelicateCoroutinesApi::class, ExperimentalDatagramApi::class)
class CancelledSendKeepsPayloadStableTests {
    @Test
    fun aSendReturnsAtOnceAndNodeHoldsItsOwnCopy() =
        GlobalScope.promise {
            withTimeout(20_000) {
                var completeSend: ((Any?) -> Unit)? = null
                var held: dynamic = null
                val fake = js("({})")
                fake.on = { _: String, _: dynamic -> }
                fake.getRecvBufferSize = { 65_536 }
                fake.removeAllListeners = { }
                fake.close = { _: dynamic -> }
                fake.unref = { }
                fake.address = { js("({address: '127.0.0.1', port: 9, family: 'IPv4'})") }
                fake.send = { msg: dynamic, _: Int, _: Int, _: Int, _: String, callback: (Any?) -> Unit ->
                    held = msg
                    completeSend = callback
                }
                val channel = AnyPeerNodeDatagramChannel(fake.unsafeCast<DgramSocket>())

                val payload = BufferFactory.Default.allocate(64.bytes)
                repeat(64) { payload.writeByte(1) }
                payload.resetForRead()

                val answer = channel.send(SocketAddress(IpAddress("127.0.0.1"), Port(9)), payload)
                assertSame(DatagramSend.Sent, answer)
                check(completeSend != null) { "the stand-in socket never saw the send" }

                // The caller reuses its buffer at once; what Node holds must not change.
                payload.position(0)
                repeat(64) { payload.writeByte(9) }
                assertEquals(1, (held[0] as Number).toInt(), "Node's held message must be a copy of the payload")
                completeSend?.invoke(null)
            }
        }
}
