@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.testsuite.failures

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.tcp.bindTcp
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testsuite.mainthread.QuicFixtures
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.TransportFailure
import com.ditchoom.udp.bindUdp
import com.ditchoom.udp.openUdp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail

/** A port that somebody holds is one answer of the real system's, whoever asked for it: TCP, QUIC, `bindUdp` or the local end of an `openUdp`. */
class PortInUseTest {
    @Test
    fun aHeldPortIsTheSameAnswerForTcpQuicAndUdp() =
        recordedTest {
            bindTcp(BindTo.loopback(LocalPort.Ephemeral)) {
                val held = LocalPort.At(port)
                inUse(held, assertIs<NotBound>(refusal("bindTcp", bindTcp(BindTo.loopback(held)) { })).why)
            }.getOrElse { fail("no port to hold: $it") }
            bindUdp(BindTo.loopback(LocalPort.Ephemeral)) {
                val port = LocalPort.At(localAddress.port)
                val at = BindTo.loopback(port)
                inUse(port, assertIs<NotBound>(refusal("bindUdp", bindUdp(at) { })).why)
                inUse(
                    port,
                    assertIs<NotBound>(refusal("bindQuic", bindQuic(Quiche, at, QuicFixtures.alpn, QuicFixtures.tlsConfig()) { })).why,
                )
                inUse(port, assertIs<NotOpened>(refusal("openUdp", openUdp(Dial("127.0.0.1", 9), from = at) { })).why)
            }.getOrElse { fail("no port to hold: $it") }
        }

    private fun refusal(
        who: String,
        answer: Outcome<Unit, Failure>,
    ): Failure = answer.fold({ fail("$who got a port that is held") }, { it })

    private fun inUse(
        port: LocalPort,
        why: TransportFailure,
    ) {
        assertEquals(port, assertIs<TransportFailure.Listen.AddressInUse>(why).port)
        assertEquals<FailureKind>(FailureKind.busy, why.kind)
    }
}
