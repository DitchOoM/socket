package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.io.testkit.contract.negotiated
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.EncodedDatagramNegotiation
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

private val realClock = RealClock(RealTime.ToConvert)

/**
 * A value sent as a datagram is encoded on the caller's thread into one datagram: it arrives and decodes whole, one
 * larger than a datagram carries is a refusal by value, before its encode when its size is stated and after it when it is
 * counted, and an encoder's own failure is rethrown unchanged.
 */
class DatagramValueSendTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)
    private val on = coreTestOptions.withDatagrams(DatagramSupport.Enabled())

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aValueIsSentAsOneDatagramAndDecodedWhereItArrives() =
        recordedBlocking {
            val got = Channel<String>(Channel.UNLIMITED)
            withCoreServer(realClock, options = on.forServer(), onConnection = { core ->
                core
                    .public()
                    .datagrams
                    .negotiated()
                    .receiveEach { got.trySend(Framed.decode(it.unguarded(), DecodeContext.Empty)) }
            }) { server ->
                val client = connectCore(realClock, server.port, loops = loops, options = on)
                val datagrams = assertIs<EncodedDatagramNegotiation.Negotiated>(client.connection.public().encodedDatagrams).encoded
                // A datagram may be lost: it is sent again until one arrives.
                val value =
                    withTimeout(ValueSendTests.WAIT) {
                        var arrived = got.tryReceive().getOrNull()
                        while (arrived == null) {
                            assertSame<DatagramSend>(DatagramSend.Sent, datagrams.send("ping", Framed))
                            delay(RETRY)
                            arrived = got.tryReceive().getOrNull()
                        }
                        arrived
                    }
                assertEquals("ping", value)
                client.connection.close(QuicError.NoError)
            }
        }

    @Test
    fun aValueLargerThanADatagramIsTooLargeAndAnEncodersFailureIsRethrown() =
        recordedBlocking {
            withCoreServer(realClock, options = on.forServer(), onConnection = { delay(HOLD) }) { server ->
                val client = connectCore(realClock, server.port, loops = loops, options = on)
                val datagrams = assertIs<EncodedDatagramNegotiation.Negotiated>(client.connection.public().encodedDatagrams).encoded
                val max =
                    client.connection.coreDatagrams.maxPayload
                        .toIntOrThrow()
                assertEquals<DatagramSend>(DatagramSend.Dropped.TooBig, datagrams.send(Unit, Filler(max + 1)))
                // A stated size over the room is answered before a slot is taken: the encoder is never run.
                val stated =
                    Refusing(IllegalStateException("encoded although its stated size is over the room"), WireSize.exact((max + 1).bytes))
                assertEquals<DatagramSend>(DatagramSend.Dropped.TooBig, datagrams.send(Unit, stated))
                val counted = Filler(max + EXTRA, WireSize.atLeast(ByteCount.ZERO))
                assertEquals<DatagramSend>(DatagramSend.Dropped.TooBig, datagrams.send(Unit, counted))
                assertSame<DatagramSend>(DatagramSend.Sent, datagrams.send(Unit, Filler(max, WireSize.atLeast(ByteCount.ZERO))))
                val own = IllegalArgumentException("the encoder's own")
                assertSame(own, assertFailsWith<IllegalArgumentException> { datagrams.send(Unit, Refusing(own)) })
                client.connection.close(QuicError.NoError)
            }
        }

    private companion object {
        const val EXTRA = 9
        const val RETRY = 50L
        const val HOLD = 5_000L
    }
}
