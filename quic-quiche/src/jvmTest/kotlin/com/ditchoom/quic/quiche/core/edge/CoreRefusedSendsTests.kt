package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.Deadline
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicSendRefusal
import com.ditchoom.quic.quiche.NativeSocketRefusal
import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.UdpError
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** A client whose every datagram the network refuses ends its handshake saying nothing could be sent, and why. */
class CoreRefusedSendsTests {
    private class RefusesEverySend(
        private val real: DatagramBatchIo,
        private val why: UdpError,
    ) : DatagramBatchIo by real {
        override fun send(batch: SendBatch): SendBatchResult = SendBatchResult.Partial(0, why)
    }

    private suspend fun connectEnd(why: UdpError): QuicConnectionEnd =
        try {
            coreConnect(
                host = Host("127.0.0.1"),
                port = 9,
                identity = Host("localhost"),
                options = coreTestOptions.withHandshakePolicy(HandshakePolicy.Bounded(500.milliseconds)),
                factory = BufferFactory.Default,
                api = loadQuicheApi(),
                deadline = ConnectDeadline.after(5.seconds, realClock.clocks),
                readPolicy = Deadline.Within(5.seconds),
                writePolicy = Deadline.Within(5.seconds),
                wrapIo = { RefusesEverySend(it, why) },
                flight = TEST_FLIGHT,
                loops = realClock.loops,
            )
            error("the connect cannot complete when nothing is sent")
        } catch (failed: QuicCloseException) {
            failed.end
        }

    @Test
    fun aHandshakeWhoseEverySendWasRefusedCarriesTheRefusal() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreRefusedSendsTests::class) {
                val end = assertIs<QuicConnectionEnd.Refused.BySystem.NothingSent>(connectEnd(UdpError.PermissionDenied))
                assertEquals(QuicSendRefusal.PermissionDenied, end.refusal)
            }
        }

    @Test
    fun anUnnamedRefusalKeepsItsNativeCode() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreRefusedSendsTests::class) {
                val end =
                    assertIs<QuicConnectionEnd.Refused.BySystem.NothingSent>(
                        connectEnd(UdpError.Unnamed(Thrown(NativeSocketRefusal(SocketRefusal.EPipe)))),
                    )
                val unnamed = assertIs<QuicSendRefusal.Unnamed>(end.refusal)
                assertEquals(SocketRefusal.EPipe, assertIs<NativeSocketRefusal>(unnamed.thrown).refusal)
            }
        }
}
