package com.ditchoom.udp

import com.ditchoom.address.LocalPort
import com.ditchoom.address.IpAddress
import com.ditchoom.address.BindTo
import com.ditchoom.address.Backlog
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A received datagram is the `message` Buffer's exact `[byteOffset, byteOffset + length)`, wrapped zero-copy
 * (a producer's later write to the chunk is visible), never the whole pool slab.
 */
@OptIn(DelicateCoroutinesApi::class, ExperimentalDatagramApi::class)
class NodeZeroCopyReceiveTests {
    @Test
    fun receivedPayloadIsTheChunkRangeAndAliasesIt() =
        GlobalScope.promise {
            withTimeout(20_000) {
                val dgram = createDgramSocket("udp4")
                val bound = CompletableDeferred<Unit>()
                val onBound: () -> Unit = { bound.complete(Unit) }
                dgram.asDynamic().bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), Backlog.AtMost(onBound))
                bound.await()
                val channel = AddressedNodeDatagramChannel(dgram)
                val chunk: dynamic =
                    js("(function() { var big = Buffer.alloc(256, 0x55); return big.subarray(40, 50); })")()
                assertEquals(40, chunk.byteOffset as Int)
                dgram.asDynamic().emit("message", chunk, js("({ address: '127.0.0.1', port: 9 })"))
                chunk.fill(0x21)
                val got = channel.receive()
                val payload =
                    (got as? DatagramReadResult.Received)?.datagram?.payload ?: fail("expected a datagram, got $got")
                assertEquals(10, payload.remaining())
                val bytes = payload.readByteArray(10)
                assertTrue(bytes.all { it == 0x21.toByte() }, "must alias the chunk: ${bytes.toList()}")
                channel.close()
            }
        }
}
