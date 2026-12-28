package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicSendRefusal
import com.ditchoom.quic.quiche.NativeSocketRefusal
import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.unnamedRefusal
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.SendBatch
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
        private val real: EndpointLinks,
        private val why: DatagramRefusal,
    ) : EndpointLinks by real {
        override fun send(batch: SendBatch): BatchSent = BatchSent.UpTo(0, why)
    }

    private suspend fun connectEnd(why: DatagramRefusal): QuicConnectionEnd =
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
                val end = assertIs<QuicConnectionEnd.Refused.BySystem.NothingSent>(connectEnd(DatagramRefusal.PeerRefusal.NotPermitted))
                assertEquals(QuicSendRefusal.PermissionDenied, end.refusal)
            }
        }

    @Test
    fun anUnnamedRefusalKeepsItsNativeCode() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreRefusedSendsTests::class) {
                val end =
                    assertIs<QuicConnectionEnd.Refused.BySystem.NothingSent>(
                        connectEnd(unnamedRefusal(NativeSocketRefusal(SocketRefusal.EPipe))),
                    )
                val unnamed = assertIs<QuicSendRefusal.Unnamed>(end.refusal)
                assertEquals(SocketRefusal.EPipe, assertIs<NativeSocketRefusal>(unnamed.thrown).refusal)
            }
        }
}
