@file:OptIn(InternalSocketApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.testkit.net

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.queue
import com.ditchoom.io.readEach
import com.ditchoom.outcome.End
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** [count] bytes of `m`: a value large enough that a connection encodes it off the caller's thread. */
private class Fill(
    val count: Int,
)

private object FillCodec : Codec<Fill> {
    override val wireSize: WireSize = WireSize.atLeast(ByteCount.ZERO)

    override fun encode(
        buffer: WriteBuffer,
        value: Fill,
        context: EncodeContext,
    ) {
        repeat(value.count) { buffer.writeByte('m'.code.toByte()) }
    }

    override fun wireSize(
        value: Fill,
        context: EncodeContext,
    ): WireSize = WireSize.exact(value.count.bytes)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Fill = error("never read")
}

/**
 * A value too large for one run is encoded off the caller's thread. On the fake network that work runs on the network's dispatcher,
 * so the virtual time of the test does not pass while a real thread encodes: the peer's read, with a deadline of 15 s, gets it.
 */
class FakeNetworkLargeWriteTests {
    @Test
    fun aValueTooLargeForARunArrivesWhole_andTheReadersDeadlineDoesNotPassWhileItIsEncoded() =
        runTest {
            val net = FakeNetwork(this)
            val config = TransportConfig.Default
            val bound = CompletableDeferred<Unit>()
            val got = CompletableDeferred<Pair<Int, Any>>()
            net.host("big.test") {
                launch {
                    net.bindTcp(BindTo.anyAddress(Port(7100)), ServerTls.Plaintext, config = config) {
                        bound.complete(Unit)
                        serve {
                            var total = 0
                            val end = readEach { total += readString().length }
                            got.complete(total to end)
                        }
                    }
                }
            }
            bound.await()
            net.connectTcp(Dial("big.test", 7100), ClientTls.Plaintext, config = config) { queue(Fill(LARGE), FillCodec) }
            val (total, end) = got.await()
            assertEquals(End.PeerFinished, end)
            assertEquals(LARGE, total)
        }

    private companion object {
        const val LARGE = 1_000_000
    }
}
